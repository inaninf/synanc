"""Exercise the embedded dashboard in a disposable Linux network and home directory."""

import base64
from contextlib import contextmanager
import fcntl
from hashlib import sha256
from http.client import HTTPSConnection
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import resource
import shutil
import socket
import ssl
import subprocess
import threading
import time


def wait_for(condition, description, seconds=10):
    deadline = time.monotonic() + seconds
    while time.monotonic() < deadline:
        result = condition()
        if result:
            return result
        time.sleep(0.05)
    raise AssertionError(f"Timed out waiting for {description}")


def connect():
    try:
        return socket.create_connection(("127.0.0.1", 2828), timeout=10)
    except ConnectionRefusedError:
        return None


class Firefox:
    """Use Firefox's built-in Marionette protocol within the isolated network."""

    def __init__(self, *, allow_pinning=False):
        Path("profile").mkdir(exist_ok=True)
        # Pinning needs Firefox UI access. Only enable it for the initial
        # setup in the test namespace, never on the restored sessions.
        flags = ["--remote-allow-system-access"] if allow_pinning else []
        self.process = subprocess.Popen([
            shutil.which("firefox-esr") or "firefox", "--headless", "--no-remote",
            "--profile", "/work/profile", "--marionette", *flags,
        ], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        self.socket = wait_for(connect, "Firefox", seconds=20)
        self.input = self.socket.makefile("rb")
        self.sequence = 0
        self.receive()
        self.command("NewSession", capabilities={})

    def receive(self):
        length = bytearray()
        while (byte := self.input.read(1)) != b":":
            if not byte or len(length) > 9:
                raise AssertionError("Missing Marionette response")
            length.extend(byte)
        return json.loads(self.input.read(int(length)))

    def command(self, action, **arguments):
        self.sequence += 1
        name = action if ":" in action else "WebDriver:" + action
        data = json.dumps([0, self.sequence, name, arguments]).encode()
        self.socket.sendall(str(len(data)).encode() + b":" + data)
        _, sequence, error, result = self.receive()
        assert sequence == self.sequence
        if error:
            raise AssertionError(f"{action} failed: {error['error']}")
        return result

    def quit(self):
        self.command("Marionette:Quit", flags=["eForceQuit"])
        self.process.wait(timeout=10)
        self.input.close()
        self.socket.close()

    def js(self, script):
        script = "const el = id => document.getElementById(id);\n" + script
        return self.command("ExecuteScript", script=script, args=[], newSandbox=False)["value"]

    def wait(self, predicate):
        wait_for(lambda: self.js("return " + predicate), predicate)

    def click(self, button):
        self.click_when_ready(f"el('{button}')", button)

    def click_when_ready(self, selector, description):
        def attempt():
            return self.js(f"""
                const button = {selector};
                if (!button?.getClientRects().length || button.disabled) return false;
                button.click();
                return true;
            """)

        wait_for(attempt, description)

    def pin_tab(self):
        self.command("Marionette:SetContext", value="chrome")
        try:
            assert self.js("gBrowser.pinTab(gBrowser.selectedTab); return gBrowser.selectedTab.pinned")
        finally:
            self.command("Marionette:SetContext", value="content")

    def select_restored_tab(self, url):
        def select():
            for handle in self.command("GetWindowHandles"):
                self.command("SwitchToWindow", handle=handle)
                if self.js("return location.href") == url:
                    return True
            return False

        wait_for(select, "Firefox to restore the pinned tab")

    def trust_dashboard(self, url, fingerprint):
        host, port = url.removeprefix("https://").rstrip("/").split(":")
        assert host == "127.0.0.1"
        cert = ssl.get_server_certificate((host, int(port)))
        assert sha256(ssl.PEM_cert_to_DER_cert(cert)).digest().hex(":").upper() == fingerprint
        try:
            self.command("Navigate", url=url)
        except AssertionError as error:
            assert "insecure certificate" in str(error)
        else:
            raise AssertionError("Firefox unexpectedly trusted a new dashboard")
        # Use Firefox's normal per-site exception in the disposable profile.
        # Never disable certificate validation for the browser session.
        panel = "document.querySelector('net-error-card')?.shadowRoot || document"
        advanced = f"({panel}).getElementById('advanced-button') || el('advancedButton')"
        self.click_when_ready(advanced, "Firefox Advanced button")

        # The warning can be redrawn while Firefox delays enabling the
        # button. Find the current enabled button and measure it together.
        def exception_position():
            return self.js(f"""
                const button = ({panel}).getElementById('exception-button') || el('exceptionDialogButton');
                if (!button?.getClientRects().length || button.disabled) return null;
                button.scrollIntoView({{block: "center"}});
                const r = button.getBoundingClientRect();
                if (!r.width || !r.height) return null;
                return [Math.round(r.x + r.width / 2), Math.round(r.y + r.height / 2)];
            """)

        x, y = wait_for(exception_position, "enabled Firefox certificate exception button")
        self.command("PerformActions", actions=[{
            "type": "pointer", "id": "mouse", "parameters": {"pointerType": "mouse"}, "actions": [
                {"type": "pointerMove", "x": x, "y": y},
                {"type": "pointerDown", "button": 0}, {"type": "pointerUp", "button": 0},
            ],
        }])
        self.wait("el('authorize') && !el('authorize').hidden")


def reader_connection():
    code = subprocess.check_output(["/synanc", "pairing", "--print-only"]).strip()
    identity = base64.urlsafe_b64decode(code)
    address = ("127.0.0.1", 8787)
    cert = ssl.get_server_certificate(address)
    if sha256(ssl.PEM_cert_to_DER_cert(cert)).digest() != identity[:32]:
        raise AssertionError("Unexpected fixture certificate")
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
    context.check_hostname = False
    context.load_verify_locations(cadata=cert)
    token = base64.urlsafe_b64encode(identity[32:]).rstrip(b"=").decode()
    headers = {"Authorization": "Bearer " + token, "Synanc-Reader-Version": "4.7.2"}
    return HTTPSConnection(*address, context=context, timeout=5), headers


def request_manifest():
    # Use the fixture's pairing to exercise the live service through to the Help dialog.
    connection, headers = reader_connection()
    try:
        connection.request("GET", "/v1/manifest", headers=headers)
        response = connection.getresponse()
        assert response.status == 200
        return json.load(response)["server_version"]
    finally:
        connection.close()


def check_progress(browser, state):
    connection, headers = reader_connection()
    try:
        connection.request("GET", "/v1/manifest", headers=headers)
        response = connection.getresponse()
        sync_id = response.getheader("Synanc-Sync-Id")
        response.read()
        assert response.status == 200 and sync_id

        def send(report, status, *, overall=None, authenticated=True, run_id=sync_id):
            fields = dict(headers) if authenticated else {}
            fields["Synanc-Sync-Id"] = run_id
            fields["Synanc-Progress"] = json.dumps(report)
            if overall is not None:
                fields["Synanc-Overall-Percent"] = str(overall)
            connection.request("POST", "/v1/progress", headers=fields)
            result = connection.getresponse()
            result.read()
            assert result.status == status, result.status

        running = dict(phase="files", position=341, total=5000, percent=40, elapsed_ms=71000, remaining_minutes=14)
        send(running, 401, authenticated=False)
        send(running, 400, run_id="0123456789abcdeF")
        send(dict(running, path="private title"), 400)
        for invalid in (100, -1, "x", "+5"):
            send(running, 400, overall=invalid)
        send(dict(phase="complete", elapsed_ms=71000), 400, overall=99)
        # A malformed final report must leave the active run open to the next update.
        send(dict(phase="complete", elapsed_ms=71000, total=0), 400)
        send(running, 204)
        browser.wait("!el('reader-sync').hidden && el('reader-task').textContent === 'Syncing files'")
        assert browser.js("return el('reader-meter').hidden && el('reader-time').textContent.includes('14 min')")
        send(running, 204, overall=53)
        send(dict(running, elapsed_ms=71500), 409, overall=12)
        browser.wait("!el('reader-meter').hidden")
        assert browser.js("return el('reader-time').textContent") == (
            "53% overall · 1 min 11 s elapsed · 40% of current file · About 14 min left in this step"
        )
        assert browser.js("return el('reader-meter').max === 100 && el('reader-meter').value === 53")
        send(dict(running, phase="moves", position=1, total=12, percent=5, elapsed_ms=72000), 204, overall=98)
        browser.wait("el('reader-task').textContent === 'Moving files' && el('reader-meter').value === 98")
        # Age the disposable status record without delaying the browser suite for a real timeout.
        record = state / "versions.lock"
        saved = json.loads(record.read_text())
        saved["progress"]["received_at"] -= 60
        record.write_text(json.dumps(saved))
        browser.wait("el('reader-task').textContent === 'Waiting for a reader update'")
        assert browser.js("return el('reader-meter').hidden && !el('reader-time').textContent.includes('left')")
        send(dict(phase="stopped", elapsed_ms=73000), 204)
        send(running, 409)
        browser.wait("el('reader-task').textContent === 'Reader sync stopped' && el('reader-meter').hidden")
        request_manifest()
        browser.wait("el('reader-sync').hidden")
    finally:
        connection.close()


def check():
    # The enclosing PID namespace tears down all children, including on assertion failure.
    Path("bin").mkdir()
    Path("run").mkdir(mode=0o700)
    manager = Path("bin/systemctl")
    manager.write_text('#!/bin/sh\necho "$@" >> /work/commands\n')
    manager.chmod(0o700)
    publisher = Path("bin/avahi-publish-service")
    publisher.write_text("#!/bin/sh\nexec sleep 180\n")
    publisher.chmod(0o700)
    books = Path("Books")
    books.mkdir()
    (books / "Book.epub").write_bytes(b"book")
    subprocess.run(["/synanc", "install", "Books"], check=True)
    ui = subprocess.Popen(["/synanc", "ui", "--no-open"], stdout=subprocess.PIPE, text=True)
    link = ui.stdout.readline().strip()
    browser = Firefox()
    browser.command("Navigate", url=link)
    browser.wait("el('state').textContent === 'Not ready'")
    assert browser.js("""
        const link = document.querySelector('link[rel="icon"]');
        if (!link) return false;
        const icon = new Image();
        icon.src = link.href;
        return icon.decode().then(() => true, () => false);
    """), "Cannot load dashboard favicon"
    browser.click("start")
    browser.wait("el('notice').textContent.startsWith('Start requested')")
    commands = Path("commands")
    before = commands.read_text()
    assert before.endswith("--user start synanc.service\n")
    browser.click("stop")
    browser.click("back")
    assert commands.read_text() == before
    browser.click("stop")
    browser.click("proceed")
    browser.wait("el('notice').textContent.startsWith('Stop requested')")
    assert commands.read_text() == before + "--user stop synanc.service\n"

    state = Path(".local/state/synanc").resolve()
    # Keep Python's ignored SIGXFSZ so the service gets a write error. A redirected log
    # would also hit the file size limit, so keep the server's diagnostics off disk.
    command = [state / "server", "run-service", state]
    server = subprocess.Popen(command, restore_signals=False, stderr=subprocess.DEVNULL)
    browser.wait("el('state').textContent === 'Ready' && el('start').hidden")
    browser.click("help")
    browser.wait("!el('versions').hidden && el('versions').textContent.includes('Sync v1')")
    # The manifest must still succeed if the diagnostic write fails after truncation.
    limits = resource.prlimit(server.pid, resource.RLIMIT_FSIZE)
    try:
        resource.prlimit(server.pid, resource.RLIMIT_FSIZE, (0, limits[1]))
        version = request_manifest()
        browser.wait("el('versions').hidden")
    finally:
        resource.prlimit(server.pid, resource.RLIMIT_FSIZE, limits)

    assert request_manifest() == version
    browser.wait("el('versions').textContent.includes('Last reader 4.7.2')")
    assert browser.js("return el('versions').textContent").startswith(f"Server {version} ")

    # Keep only the version record unavailable through startup and the first request.
    server.terminate()
    server.wait(timeout=5)
    browser.wait("el('state').textContent === 'Not ready'")
    with (state / "versions.lock").open("wb") as record:
        fcntl.flock(record, fcntl.LOCK_EX | fcntl.LOCK_NB)
        server = subprocess.Popen(command, stderr=subprocess.DEVNULL)
        browser.wait("el('state').textContent === 'Ready' && el('versions').hidden")
        assert request_manifest() == version
    assert request_manifest() == version
    browser.wait("!el('versions').hidden && el('versions').textContent.includes('Last reader 4.7.2')")
    browser.click("done")
    check_progress(browser, state)
    browser.click("pair")
    browser.wait("el('pairing').open")
    # Lose the reply after the real dashboard has cancelled. The page must
    # recover the result without either a second Cancel or another renewal.
    browser.js("""
        window.pairRequests = [];
        window.savedFetch = window.fetch;
        window.fetch = async (url, options) => {
            if (url.startsWith('/api/')) window.pairRequests.push(url);
            const response = await window.savedFetch(url, options);
            if (url === '/api/cancel') {
                await response.text();
                throw new TypeError('Lost Cancel reply');
            }
            return response;
        };
    """)
    browser.click("cancel-pair")
    browser.wait("!el('pairing').open && el('notice').textContent.includes('No credentials')")
    calls = browser.js("window.fetch = window.savedFetch; return window.pairRequests")
    assert calls.count("/api/cancel") == 1
    assert calls[calls.index("/api/cancel") + 1] == "/api/pair-result"
    browser.click("pair")
    browser.wait("el('pairing').open")

    # A second tab has the same dashboard key but must never take over the code.
    owner = browser.command("GetWindowHandle")["value"]
    other = browser.command("NewWindow", type="tab")["handle"]
    browser.command("SwitchToWindow", handle=other)
    browser.command("Navigate", url=link)
    browser.wait("el('state').textContent === 'Ready'")
    assert not browser.js("return el('pairing').open")
    browser.command("SwitchToWindow", handle=owner)
    time.sleep(6)
    assert browser.js("return el('pairing').open && el('digits').textContent.length === 9")
    browser.command("CloseWindow")
    browser.command("SwitchToWindow", handle=other)
    time.sleep(6)
    browser.click("pair")
    browser.wait("el('pairing').open")
    browser.click("cancel-pair")
    browser.wait("!el('pairing').open")

    browser.click("edit")
    browser.wait("el('editor').open")
    browser.js("el('rules').value = '*.epub'; el('rules').dispatchEvent(new Event('input'))")
    browser.click("save")
    browser.wait("!el('editor').open && el('files').textContent === '0'")
    assert (books / ".synancignore").read_text() == "*.epub"
    for i, suffix in enumerate(["EPUB", "pdf", "PDF", "cbz", "CBR", "cbr", "txt", "md", "jpg", "zip"]):
        (books / f"{i}.{suffix}").write_bytes(b"book")
    browser.click("scan")
    browser.wait("el('files').textContent === '10'")
    for name, count in {"epub": 1, "pdf": 2, "comics": 3, "other": 4}.items():
        assert browser.js(f"return document.querySelector('.legend [data-format={name}] b').textContent") == str(count)
        width = browser.js(f"return document.querySelector('.distribution [data-format={name}]').style.width")
        assert width == f"{10 * count}%"
    print("Firefox dashboard checks passed", flush=True)
    server.terminate()
    server.wait(timeout=5)
    browser.quit()
    check_pinned(Firefox(allow_pinning=True), state)


def check_pinned(browser, state):
    def launch():
        return subprocess.Popen([state / "server", "run-dashboard", state])

    def issue():
        return subprocess.Popen(["/synanc", "ui", "--pin", "--no-open"], text=True, stdout=subprocess.PIPE)

    def connect(setup):
        link, _, code = setup
        browser.wait("el('authorize') && !el('authorize').hidden")
        browser.js(f"el('browser-code').value = {json.dumps(code)}")
        browser.click("remember")
        browser.wait("el('state')?.textContent === 'Not ready'")
        assert browser.js("return location.href") == link
        browser.wait("navigator.serviceWorker.ready.then(registration => !!registration.active)")

    def details(process):
        output, _ = process.communicate(timeout=12)
        assert process.returncode == 0
        lines = output.splitlines()
        code = next(line.split(": ")[1] for line in lines if line.startswith("One-time browser code"))
        assert code not in lines[0] and "#" not in lines[0] and "?" not in lines[0]
        return lines[0], lines[1].split(": ")[1], code

    onboarding = issue()
    wait_for(lambda: (state / "dashboard.json").exists(), "HTTPS dashboard identity")
    ui = launch()
    setup = details(onboarding)
    url, fingerprint, _ = setup
    browser.trust_dashboard(url, fingerprint)
    browser.js("el('browser-code').value = 'x'.repeat(43)")
    browser.click("remember")
    browser.wait("!el('access-error').hidden")
    connect(setup)
    browser.pin_tab()
    browser.quit()
    browser = Firefox()
    browser.select_restored_tab(url)
    browser.wait("el('state').textContent === 'Not ready'")
    print("Firefox remembered dashboard access", flush=True)

    # Drop the reply to a real Start request. Restoring contact must not repeat it.
    manager = Path("bin/systemctl")
    with manager.open("a") as out:
        out.write('if [ "$*" = "--user start synanc.service" ]; then sleep 3; fi\n')
    commands = Path("commands")
    before = commands.read_text()
    browser.click("start")
    wait_for(lambda: commands.read_text() != before, "start command")
    ui.kill()
    ui.wait(timeout=5)
    browser.wait("!el('connection').hidden && el('start').disabled")
    assert commands.read_text() == before + "--user start synanc.service\n"
    check_other_listener(url, browser)
    first = simulate_updated_build(browser)
    subprocess.run(["/synanc", "install"], check=True)
    after = commands.read_text()
    ui = launch()
    browser.wait(f"performance.timeOrigin !== {first} && el('connection')?.hidden && !el('start').disabled")
    assert browser.js("return !el('error').hidden && el('error').textContent.includes('Check the result')")
    assert browser.js("return history.state === null")
    assert commands.read_text() == after
    assert browser.js("return location.href") == url
    print("Pinned dashboard reconnected after an update without replaying Start", flush=True)

    check_incomplete_reply(browser, commands)
    # Restart the dashboard while a pairing is open. The replacement
    # cannot tell the tab whether the previous job delivered credentials.
    server = subprocess.Popen([state / "server", "run-service", state], stderr=subprocess.DEVNULL)
    browser.click("pair")
    browser.wait("el('pairing').open")
    ui.kill()
    ui.wait(timeout=5)
    first = simulate_updated_build(browser)
    ui = launch()
    browser.wait(f"performance.timeOrigin !== {first} && el('state')?.textContent === 'Ready'")
    assert browser.js("return !el('error').hidden && el('error').textContent.includes('Check the reader')")
    server.terminate()
    server.wait(timeout=5)
    ui.terminate()
    ui.wait(timeout=5)
    after = commands.read_text()

    # The first release had no reconnect code if its script request
    # failed during restart. A normal reload must keep browser access.
    load_previous_document(browser, state, url, missing_script=True)
    ui = launch()
    browser.wait("fetch('/style.css').then(r => r.ok, () => false)")
    assert browser.js("return document.title === 'Initial dashboard'")
    browser.command("Refresh")
    browser.wait("el('state')?.textContent === 'Not ready'")
    ui.terminate()
    ui.wait(timeout=5)

    load_previous_document(browser, state, url)
    ui = launch()
    browser.wait("fetch('/style.css').then(r => r.ok, () => false)")
    # Finish loading the old document's script from the updated job.
    browser.js("""
        const script = document.createElement('script');
        script.src = '/app.js';
        document.head.append(script);
    """)
    browser.wait("el('state')?.textContent === 'Not ready'")
    browser.wait("navigator.serviceWorker.controller?.scriptURL.endsWith('/worker.js')")
    assert commands.read_text() == after
    print("Upgraded the document and service worker without closing the pinned tab", flush=True)

    page, policy = browser.js("""
        return fetch('/').then(async r => [await r.text(), r.headers.get('content-security-policy')]);
    """)
    ui.terminate()
    ui.wait(timeout=5)
    interrupted_update(browser, state, url, page, policy)
    ui = launch()
    browser.wait("el('state')?.textContent === 'Not ready' && !document.title.startsWith('Old ')")
    assert commands.read_text() == after
    print("Recovered from a partial page and an update before the first status poll", flush=True)

    browser.quit()
    ui.terminate()
    ui.wait(timeout=5)
    browser = Firefox()
    browser.select_restored_tab(url)
    browser.wait("document.title.includes('Waiting')")
    first = browser.js("return performance.timeOrigin")
    browser.wait(f"performance.timeOrigin !== {first} && document.title.includes('Waiting')")
    ui = launch()
    browser.wait("el('state')?.textContent === 'Not ready'")
    browser.js("localStorage.clear()")
    browser.wait("el('authorize') && !el('authorize').hidden && el('dashboard').hidden")
    connect(details(issue()))
    subprocess.run(["/synanc", "ui", "--revoke"], check=True)
    browser.wait("el('authorize') && !el('authorize').hidden && el('dashboard').hidden")
    assert browser.js("return localStorage.length") == 0
    connect(details(issue()))
    browser.quit()
    ui.terminate()
    ui.wait(timeout=5)
    print("Browser-first restart, clearing site data and revocation passed", flush=True)


def simulate_updated_build(browser):
    # Change the revision on the first successful status poll after a restart.
    # Reloading the page restores the real fetch implementation.
    return browser.js("""
        const request = window.fetch.bind(window);
        window.fetch = async (url, options) => {
            const response = await request(url, options);
            if (url !== '/api/status' || !response.ok) return response;
            const status = await response.json();
            status.dashboard = 'new-build';
            return Response.json(status);
        };
        return performance.timeOrigin;
    """)


def check_incomplete_reply(browser, commands):
    # Lose the body after Stop succeeded and the browser received the headers.
    before = commands.read_text()
    browser.js("""
        const request = window.fetch.bind(window);
        window.fetch = async (url, options) => {
            const response = await request(url, options);
            if (url !== '/api/stop' || !response.ok) return response;
            window.fetch = request;
            return new Response((await response.text()).slice(0, 1));
        };
    """)
    browser.click("stop")
    browser.click("proceed")
    browser.wait("el('error').textContent.includes('Connection lost') && !el('stop').disabled")
    assert commands.read_text() == before + "--user stop synanc.service\n"


@contextmanager
def serve_fixture(port, context, handler):
    with ThreadingHTTPServer(("127.0.0.1", port), handler) as listener:
        listener.socket = context.wrap_socket(listener.socket, server_side=True)
        thread = threading.Thread(target=listener.serve_forever, daemon=True)
        thread.start()
        try:
            yield
        finally:
            listener.shutdown()
            thread.join()


def previous_dashboard(state, document, policy, *, interrupt=None):
    profile = json.loads((state / "dashboard.json").read_text())
    Path("fixture.crt").write_text(profile["certificate"])
    Path("fixture.key").write_text(profile["key"])
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain("fixture.crt", "fixture.key")

    class Previous(BaseHTTPRequestHandler):
        def do_GET(self):
            nonlocal interrupt
            if self.path == "/":
                mime, data = "text/html; charset=utf-8", document.encode()
            elif self.path == "/previous-worker.js":
                mime, data = "text/javascript", b"self.skipWaiting()"
            else:
                self.send_error(503)
                return
            self.send_response(200)
            self.send_header("Content-Type", mime)
            self.send_header("Content-Security-Policy", policy)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            if interrupt and self.path == "/":
                mode, interrupt = interrupt, None
                self.wfile.write(data[:1000])
                if mode == "stall":
                    # Keep the body incomplete until the browser gives up.
                    self.connection.settimeout(15)
                    self.connection.recv(1)
                return
            self.wfile.write(data)

        def do_POST(self):
            self.close_connection = True

        def log_message(self, *args):
            pass

    return serve_fixture(profile["port"], context, Previous)


def load_previous_document(browser, state, url, *, missing_script=False):
    # Reproduce the first release's external script policy. Give the old
    # worker a distinct URL so we can observe which one controls the tab.
    policy = "default-src 'none'; script-src 'self'; connect-src 'self'; worker-src 'self'; style-src 'self'"
    document = "<!doctype html><title>Initial dashboard</title>"
    if missing_script:
        document += '<script src="/app.js" defer></script>'
    with previous_dashboard(state, document, policy):
        browser.command("Navigate", url=url)
        browser.wait("document.title === 'Initial dashboard'")
        if missing_script:
            browser.wait("performance.getEntriesByName(location.origin + '/app.js').length === 1")
        browser.js("return navigator.serviceWorker.register('/previous-worker.js').then(() => true)")
        browser.wait("navigator.serviceWorker.controller?.scriptURL.endsWith('/previous-worker.js')")


def interrupted_update(browser, state, url, page, policy):
    # First stop mid-response, then stop after the HTML but before any other asset or API.
    old = page.replace('data-revision="', 'data-revision="old-', 1).replace("<title>", "<title>Old ", 1)
    with previous_dashboard(state, old, policy, interrupt="disconnect"):
        browser.command("Navigate", url=url)
        browser.wait("document.title.includes('Waiting')")
    with previous_dashboard(state, old, policy, interrupt="stall"):
        browser.command("Navigate", url=url)
        browser.wait("document.title.includes('Waiting')")
        browser.wait("document.title.startsWith('Old ') && el('connection') && !el('connection').hidden")


def check_other_listener(url, browser):
    requests = []

    class Other(BaseHTTPRequestHandler):
        def do_POST(self):
            requests.append(self.path)
            self.send_error(403)

    port = int(url.rstrip("/").rsplit(":", 1)[1])
    subprocess.run([
        "openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-subj", "/CN=other",
        "-addext", "subjectAltName=IP:127.0.0.1", "-keyout", "other.key", "-out", "other.crt",
    ], check=True, stderr=subprocess.DEVNULL)
    context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
    context.load_cert_chain("other.crt", "other.key")
    contacts = []
    context.set_servername_callback(lambda *_: contacts.append(1))
    with serve_fixture(port, context, Other):
        wait_for(lambda: contacts, "Firefox reconnect attempt")
        assert browser.js("return !el('connection').hidden")
        result = subprocess.run(["/synanc", "ui", "--no-open"], capture_output=True)
        assert result.returncode != 0 and not result.stdout
    assert not requests, "unexpected HTTP request to the wrong certificate"


if __name__ == "__main__":
    # Run only the test entry point in the namespace. No host home, service bus or display.
    subprocess.run([
        "bwrap", "--die-with-parent", "--unshare-net", "--unshare-pid", "--new-session",
        "--proc", "/proc", "--dev", "/dev", "--tmpfs", "/tmp", "--tmpfs", "/run",
        "--tmpfs", "/var", "--tmpfs", "/work", "--chdir", "/work",
        "--ro-bind", "/usr", "/usr", "--ro-bind", "/etc", "/etc",
        "--ro-bind", "/bin", "/bin", "--ro-bind", "/lib", "/lib",
        "--ro-bind-try", "/lib64", "/lib64",
        "--ro-bind", "target/release/synanc", "/synanc",
        "--ro-bind", __file__, "/work/dashboard_browser.py",
        "--clearenv", "--setenv", "HOME", "/work", "--setenv", "LANG", "C.UTF-8",
        "--setenv", "PATH", "/work/bin:/usr/bin:/bin", "--setenv", "XDG_RUNTIME_DIR", "/work/run",
        "/usr/bin/python3", "-c", "import dashboard_browser; dashboard_browser.check()",
    ], check=True, timeout=210)
