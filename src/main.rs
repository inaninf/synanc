mod discovery;
mod identity;
mod pairing;
mod service;
mod ui;

use anyhow::{Context, Result, ensure};
use bytes::Bytes;
use clap::{Parser, Subcommand};
use futures_util::TryStreamExt;
use http_body_util::{BodyExt, Full, StreamBody, combinators::UnsyncBoxBody};
use hyper::body::{Body as _, Frame, Incoming};
use hyper::header::{AUTHORIZATION, CACHE_CONTROL, CONTENT_LENGTH, CONTENT_TYPE};
use hyper::server::conn::http1;
use hyper::service::service_fn;
use hyper::{Method, Request, Response, StatusCode};
use hyper_util::rt::{TokioIo, TokioTimer};
use identity::{Identity, Pairing};
use rusqlite::{Connection, OpenFlags};
use std::convert::Infallible;
use std::fs::{self, DirBuilder, File, OpenOptions};
use std::io::{self, IsTerminal};
use std::net::SocketAddr;
use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use synanc::{Catalog, Manifest};
use tokio::net::TcpListener;
use tokio::sync::Semaphore;
use tokio_rustls::TlsAcceptor;
use tokio_util::io::ReaderStream;

const MAX_CONNECTIONS: usize = 32;

// A child can inherit other tests' sockets and locks until exec closes them.
// Keep OpenSSL startup apart from tests that immediately reclaim a resource.
#[cfg(test)]
static TEST_DESCRIPTORS: tokio::sync::Mutex<()> = tokio::sync::Mutex::const_new(());

#[derive(Parser)]
#[command(
    version,
    arg_required_else_help = true,
    args_conflicts_with_subcommands = true,
    about = "Serve a read-only book collection to a paired reader"
)]
struct Args {
    #[command(subcommand)]
    command: Option<Command>,
    /// Directory containing the laptop's books
    #[arg(required = true)]
    library: Option<PathBuf>,
    /// Bind to the laptop's Wi-Fi IP to allow the reader to connect
    #[arg(long, default_value = "127.0.0.1:8787")]
    listen: SocketAddr,
    /// Directory for the private pairing key and digest cache
    #[arg(long)]
    state_dir: Option<PathBuf>,
    /// Print the secret pairing code for entry on the reader
    #[arg(long)]
    show_pairing: bool,
    /// Revoke the old code for all readers, print the new code and serve the library
    #[arg(long)]
    rotate_pairing: bool,
}

#[derive(Subcommand)]
enum Command {
    /// Install and start at login, or update an existing installation from this binary
    Install {
        /// Laptop book folder. Omit when updating the installed service
        library: Option<PathBuf>,
        /// HTTPS socket (first install defaults to 0.0.0.0:8787 on all IPv4 networks)
        #[arg(long)]
        listen: Option<SocketAddr>,
    },
    /// Show the configured library, address and whether the service is ready
    Status,
    /// Manage the installed service in a local browser
    Ui {
        /// Print the dashboard link instead of opening the browser
        #[arg(long)]
        no_open: bool,
        /// Enable a local HTTPS dashboard at login and authorize Firefox
        #[arg(long, conflicts_with_all = ["unpin", "revoke"])]
        pin: bool,
        /// Disable the dashboard login job and forget its HTTPS identity and browser access
        #[arg(long, conflicts_with_all = ["no_open", "revoke"])]
        unpin: bool,
        /// Revoke browser access and outstanding setup codes without changing reader pairing
        #[arg(long, conflicts_with = "no_open")]
        revoke: bool,
    },
    /// Start the installed service
    Start,
    /// Stop serving until the next login or manual start
    Stop,
    /// Remove the login service but keep the books, pairing and catalog
    Uninstall,
    #[command(hide = true)]
    RunService { state: PathBuf },
    #[command(hide = true)]
    RunDashboard { state: PathBuf },
    #[command(hide = true)]
    RunDiscovery {
        listen: SocketAddr,
        pairing_port: u16,
        hostname: Option<String>,
    },
    /// Pair one reader with eight digits for up to two minutes
    Pairing {
        /// Revoke every reader's current token before pairing
        #[arg(long)]
        rotate: bool,
        /// Print the permanent 64-character credential without opening a pairing session
        #[arg(long)]
        print_only: bool,
        /// HTTPS listener of a foreground server, for example 192.168.1.10:8787
        #[arg(long, conflicts_with = "print_only")]
        listen: Option<SocketAddr>,
        /// Use the state of a foreground server with a custom state directory
        #[arg(long)]
        state_dir: Option<PathBuf>,
    },
}

type Body = UnsyncBoxBody<Bytes, io::Error>;

struct Service {
    catalog: Mutex<Catalog>,
    identity: Mutex<Connection>,
    versions: Option<service::LiveVersions>,
    _server_lock: File,
}

fn default_state_dir() -> Result<PathBuf> {
    if cfg!(target_os = "macos") {
        return Ok(
            PathBuf::from(std::env::var_os("HOME").context("set --state-dir")?)
                .join("Library/Application Support/synanc"),
        );
    }
    if let Some(state) = std::env::var_os("XDG_STATE_HOME") {
        return Ok(PathBuf::from(state).join("synanc"));
    }
    Ok(
        PathBuf::from(std::env::var_os("HOME").context("set --state-dir")?)
            .join(".local/state/synanc"),
    )
}

fn open_private_file(path: &Path) -> io::Result<File> {
    OpenOptions::new()
        .read(true)
        .write(true)
        .create(true)
        .truncate(false)
        .mode(0o600)
        .open(path)
}

// Older servers hold server.lock and keep their token in memory. Refuse to
// revoke a code while any of them could still accept it.
fn rotation_lock(state: &Path) -> Result<File> {
    let lock = open_private_file(&state.join("server.lock"))?;
    lock.try_lock()
        .context("stop older synanc servers before rotating the pairing code")?;
    Ok(lock)
}

fn read_or_rotate_pairing(state: &Path, pairing: Pairing) -> Result<String> {
    let path = state.join("synanc.sqlite3");
    ensure!(
        path.try_exists()?,
        "no saved pairing in {}",
        state.display()
    );
    match pairing {
        Pairing::Reuse => {
            let db = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_ONLY)?;
            Identity::saved_code(&db)
        }
        Pairing::Rotate => {
            let _lock = rotation_lock(state)?;
            let mut db = Connection::open_with_flags(path, OpenFlags::SQLITE_OPEN_READ_WRITE)?;
            let identity = Identity::load(&mut db, state, Pairing::Rotate)?;
            eprintln!("Previous pairing revoked for all readers.");
            Ok(identity.pairing_code)
        }
    }
}

fn prepare_state(state: &Path, library: &Path, pairing: Pairing) -> Result<(File, PathBuf)> {
    DirBuilder::new()
        .recursive(true)
        .mode(0o700)
        .create(state)?;
    ensure!(
        !state.canonicalize()?.starts_with(library),
        "state directory must be outside the library"
    );
    let lock = open_private_file(&state.join("serving.lock"))?;
    let path = state.join("synanc.sqlite3");
    match pairing {
        Pairing::Rotate => {
            lock.try_lock().context(
                "stop all servers using this state directory before rotating the pairing code",
            )?;
            ensure!(path.try_exists()?, "no saved pairing to rotate");
        }
        Pairing::Reuse => {
            lock.try_lock_shared().context(
                "another server started with --rotate-pairing is using this state directory",
            )?;
            open_private_file(&path)?;
        }
    }
    Ok((lock, path))
}

fn scan_library(catalog: &mut Catalog) -> Result<Manifest> {
    let interactive = io::stderr().is_terminal();
    let start = Instant::now();
    let mut last_update = 0;
    let scan = catalog.scan_with_progress(|stats| {
        if interactive {
            let seconds = start.elapsed().as_secs();
            if seconds > last_update {
                eprint!(
                    "\rIndexing... {} MiB read in {seconds}s   Files hashed: {}",
                    stats.hashed_bytes / (1024 * 1024),
                    stats.hashed_files,
                );
                last_update = seconds;
            }
        }
        Ok(())
    });
    if last_update > 0 {
        eprintln!();
    }
    let (manifest, stats) = scan.context("scanning the library")?;
    eprintln!(
        "{} files, hashed {} ({} bytes) in {:.2?}",
        manifest.files.len(),
        stats.hashed_files,
        stats.hashed_bytes,
        start.elapsed()
    );
    Ok(manifest)
}

#[tokio::main(flavor = "multi_thread", worker_threads = 2)]
async fn main() -> Result<()> {
    let args = Args::parse();
    if let Some(command) = args.command {
        return match command {
            Command::Pairing {
                rotate,
                print_only,
                listen,
                state_dir,
            } => {
                let state = state_dir.map_or_else(default_state_dir, Ok)?;
                let pairing = if rotate {
                    Pairing::Rotate
                } else {
                    Pairing::Reuse
                };
                if print_only {
                    let _session = if rotate {
                        Some(pairing::session_lock(&state)?)
                    } else {
                        None
                    };
                    let credential = read_or_rotate_pairing(&state, pairing)?;
                    println!("{credential}");
                    return Ok(());
                }
                pairing::run(&state, listen, pairing).await
            }
            Command::RunService { state } => {
                let executable = service::Executable::running()?;
                let config = service::settings(&state)?;
                run_server(config, state, Startup::Managed(executable)).await
            }
            Command::RunDiscovery {
                listen,
                pairing_port,
                hostname,
            } => discovery::run(listen, pairing_port, hostname.as_deref()),
            Command::Install { library, listen } => service::install(library, listen),
            Command::Status => service::status(),
            Command::Ui {
                no_open,
                pin,
                unpin,
                revoke,
            } => {
                let state = default_state_dir()?;
                if unpin || revoke {
                    let _lock = service::management_lock(&state)?;
                    if unpin {
                        service::dashboard::disable(&state)?;
                        println!("Removed the dashboard login job and browser access.");
                    } else {
                        service::dashboard::revoke(&state)?;
                        println!("Revoked pinned browser access. Reader pairing is unchanged.");
                    }
                    Ok(())
                } else if pin || service::dashboard::enabled(&state)? {
                    ui::open_pinned(state, pin, no_open).await
                } else {
                    ui::run(no_open).await
                }
            }
            Command::RunDashboard { state } => ui::run_pinned(state).await,
            Command::Start => {
                service::start(&default_state_dir()?)?;
                println!("Start requested. Check readiness with 'synanc status'.");
                Ok(())
            }
            Command::Stop => {
                service::stop(&default_state_dir()?)?;
                println!("Stopped until the next login or 'synanc start'.");
                Ok(())
            }
            Command::Uninstall => service::uninstall(),
        };
    }
    let library = args.library.context("supply a library directory")?;
    let state = args.state_dir.map_or_else(default_state_dir, Ok)?;
    let startup = if args.rotate_pairing {
        Startup::Rotate
    } else if args.show_pairing {
        Startup::ShowPairing
    } else {
        Startup::Foreground
    };
    let config = service::Settings {
        library,
        listen: args.listen,
    };
    run_server(config, state, startup).await
}

enum Startup {
    Managed(service::Executable),
    Foreground,
    ShowPairing,
    Rotate,
}

struct IndexedLibrary {
    catalog: Catalog,
    identity: Connection,
    lock: File,
}

fn index_library(state: &Path, library: &Path, pairing: Pairing) -> Result<IndexedLibrary> {
    let root = fs::canonicalize(library).context("opening library directory")?;
    let (lock, db_path) = prepare_state(state, &root, pairing)?;
    let open_db = || Connection::open_with_flags(&db_path, OpenFlags::SQLITE_OPEN_READ_WRITE);
    let mut catalog = Catalog::open(&root, open_db()?)?;
    eprintln!("Indexing the library. The first pass reads each source file.");
    scan_library(&mut catalog)?;
    Ok(IndexedLibrary {
        catalog,
        identity: open_db()?,
        lock,
    })
}

async fn run_server(config: service::Settings, state: PathBuf, startup: Startup) -> Result<()> {
    let pairing = match startup {
        Startup::Rotate => Pairing::Rotate,
        _ => Pairing::Reuse,
    };
    let mut library = index_library(&state, &config.library, pairing)?;
    let listener = TcpListener::bind(config.listen)
        .await
        .context("binding HTTPS listener")?;
    let address = listener.local_addr()?;
    // Preserve the previous pairing if the library scan or listener setup fails.
    let identity = {
        let _locks = match pairing {
            Pairing::Rotate => Some((pairing::session_lock(&state)?, rotation_lock(&state)?)),
            Pairing::Reuse => None,
        };
        Identity::load(&mut library.identity, &state, pairing)?
    };
    let ready = match &startup {
        Startup::Managed(executable) => Some(service::mark_ready(&state, address, executable)?),
        _ => None,
    };
    eprintln!("Listening on https://{address}");
    if matches!(startup, Startup::ShowPairing | Startup::Rotate) {
        println!("{}", identity.pairing_code);
    }

    let service = Service {
        catalog: Mutex::new(library.catalog),
        identity: Mutex::new(library.identity),
        versions: ready.as_ref().map(|_| service::LiveVersions::start(&state)),
        _server_lock: library.lock,
    };
    serve(listener, identity.tls, service).await
}

async fn serve(listener: TcpListener, tls: TlsAcceptor, service: Service) -> Result<()> {
    let service = Arc::new(service);
    let connections = Arc::new(Semaphore::new(MAX_CONNECTIONS));
    let mut next_limit_warning = Instant::now();
    loop {
        let (socket, _) = listener.accept().await?;
        let Ok(permit) = connections.clone().try_acquire_owned() else {
            let now = Instant::now();
            if now >= next_limit_warning {
                eprintln!("Refused a connection. All {MAX_CONNECTIONS} connections are in use.");
                next_limit_warning = now + Duration::from_secs(60);
            }
            continue;
        };
        // A small body can be ready while the client still owes an ACK for the headers.
        let _ = socket.set_nodelay(true);
        let tls = tls.clone();
        let service = service.clone();
        tokio::spawn(async move {
            let _permit = permit;
            let Ok(Ok(stream)) =
                tokio::time::timeout(Duration::from_secs(10), tls.accept(socket)).await
            else {
                return;
            };
            let _ = http1::Builder::new()
                .timer(TokioTimer::new())
                .header_read_timeout(Duration::from_secs(20))
                .max_headers(32)
                .serve_connection(
                    TokioIo::new(stream),
                    service_fn(move |req| handle_request(service.clone(), req)),
                )
                .await;
        });
    }
}

fn full(status: StatusCode, data: impl Into<Bytes>, mime: &'static str) -> Response<Body> {
    let body = Full::new(data.into()).map_err(|never| match never {});
    Response::builder()
        .status(status)
        .header(CONTENT_TYPE, mime)
        .header(CACHE_CONTROL, "no-store")
        .body(body.boxed_unsync())
        .expect("the response uses valid status codes and static headers")
}

fn error(status: StatusCode) -> Response<Body> {
    full(
        status,
        status.canonical_reason().unwrap_or("Error"),
        "text/plain",
    )
}

async fn handle_request(
    service: Arc<Service>,
    req: Request<Incoming>,
) -> Result<Response<Body>, Infallible> {
    let Some(provided) = req
        .headers()
        .get(AUTHORIZATION)
        .and_then(|h| h.as_bytes().strip_prefix(b"Bearer "))
        .filter(|token| token.len() == 22)
    else {
        return Ok(error(StatusCode::UNAUTHORIZED));
    };

    let token = provided.to_vec();
    let response = tokio::task::spawn_blocking(move || {
        let db = service
            .identity
            .lock()
            .map_err(|_| anyhow::anyhow!("identity lock poisoned"))?;
        if !identity::authorized(&db, &token)? {
            return Ok(error(StatusCode::UNAUTHORIZED));
        }
        drop(db);
        if req.method() == Method::POST && req.uri().path() == "/v1/progress" {
            if !req.body().is_end_stream() {
                return Ok(error(StatusCode::BAD_REQUEST));
            }
            return Ok(service.progress(req.headers()));
        }
        if req.method() != Method::GET {
            return Ok(error(StatusCode::METHOD_NOT_ALLOWED));
        }
        service.get(req.uri().path(), req.headers())
    });
    match response.await {
        Ok(Ok(response)) => return Ok(response),
        Ok(Err(err)) => eprintln!("Request failed: {err:#}"),
        Err(err) => eprintln!("Request task failed: {err}"),
    }
    Ok(error(StatusCode::SERVICE_UNAVAILABLE))
}

impl Service {
    fn progress(&self, headers: &hyper::HeaderMap) -> Response<Body> {
        let Some(versions) = &self.versions else {
            return error(StatusCode::NOT_FOUND);
        };
        let id = headers
            .get("synanc-sync-id")
            .and_then(|id| id.to_str().ok())
            .filter(|id| {
                id.len() == 16 && id.bytes().all(|b| matches!(b, b'0'..=b'9' | b'a'..=b'f'))
            })
            .and_then(|id| u64::from_str_radix(id, 16).ok());
        let report = headers
            .get("synanc-progress")
            .and_then(|header| service::Report::parse(header.as_bytes()));
        let (Some(id), Some(report)) = (id, report) else {
            return error(StatusCode::BAD_REQUEST);
        };
        // Older servers reject unknown fields in the JSON report but ignore extra headers.
        let overall = if let Some(header) = headers.get("synanc-overall-percent") {
            let percent = header
                .to_str()
                .ok()
                .filter(|s| s.len() <= 2 && s.bytes().all(|b| b.is_ascii_digit()))
                .and_then(|s| s.parse::<u8>().ok());
            if report.finished() || percent.is_none() {
                return error(StatusCode::BAD_REQUEST);
            }
            percent
        } else {
            None
        };
        if !versions.report(id, report, overall) {
            return error(StatusCode::CONFLICT);
        }
        full(StatusCode::NO_CONTENT, Bytes::new(), "text/plain")
    }

    fn get(&self, path: &str, headers: &hyper::HeaderMap) -> Result<Response<Body>> {
        let mut catalog = self
            .catalog
            .lock()
            .map_err(|_| anyhow::anyhow!("catalog lock poisoned"))?;
        if path == "/v1/manifest" {
            let manifest = scan_library(&mut catalog)?;
            let sync_id = self.versions.as_ref().and_then(|versions| {
                let reader = headers
                    .get("synanc-reader-version")
                    .and_then(|value| value.to_str().ok());
                versions.observe(reader)
            });
            drop(catalog);
            let json = serde_json::to_vec(&manifest)?;
            let mut response = full(StatusCode::OK, json, "application/json");
            if let Some(id) = sync_id {
                response
                    .headers_mut()
                    .insert("synanc-sync-id", format!("{id:016x}").parse()?);
            }
            return Ok(response);
        }

        if let Some(requested) = path
            .strip_prefix("/v")
            .and_then(|p| p.strip_suffix("/manifest"))
            && !requested.is_empty()
            && requested.bytes().all(|byte| byte.is_ascii_digit())
        {
            let mut response = error(StatusCode::NOT_ACCEPTABLE);
            response.headers_mut().insert(
                "synanc-sync-version",
                u16::from(synanc::SYNC_PROTOCOL).into(),
            );
            return Ok(response);
        }
        let Some(digest) = path.strip_prefix("/v1/blobs/") else {
            return Ok(error(StatusCode::NOT_FOUND));
        };
        let file = match catalog.open_blob(digest) {
            Ok(Some(file)) => file,
            Ok(None) => return Ok(error(StatusCode::NOT_FOUND)),
            Err(e) => {
                eprintln!("Book changed or unavailable: {e:#}");
                return Ok(error(StatusCode::CONFLICT));
            }
        };
        let size = file.metadata()?.len();
        let stream = ReaderStream::with_capacity(tokio::fs::File::from_std(file), 128 * 1024);
        Ok(Response::builder()
            .header(CONTENT_TYPE, "application/octet-stream")
            .header(CONTENT_LENGTH, size)
            .header(CACHE_CONTROL, "no-store")
            .body(StreamBody::new(stream.map_ok(Frame::data)).boxed_unsync())?)
    }
}
