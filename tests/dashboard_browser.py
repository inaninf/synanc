"""Exercise the embedded dashboard in a disposable Linux network and home directory."""

import base64
import fcntl
from hashlib import sha256
from http.client import HTTPSConnection
import json
from pathlib import Path
import resource
import shutil
import socket
import ssl
import subprocess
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

    def __init__(self):
        Path("profile").mkdir()
        subprocess.Popen([
            shutil.which("firefox-esr") or "firefox", "--headless", "--no-remote",
            "--profile", "/work/profile", "--marionette", "about:blank",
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
        data = json.dumps([0, self.sequence, "WebDriver:" + action, arguments]).encode()
        self.socket.sendall(str(len(data)).encode() + b":" + data)
        _, sequence, error, result = self.receive()
        assert sequence == self.sequence
        if error:
            raise AssertionError(f"{action} failed: {error['error']}")
        return result

    def js(self, script):
        script = "const el = id => document.getElementById(id);\n" + script
        return self.command("ExecuteScript", script=script, args=[], newSandbox=False)["value"]

    def wait(self, predicate):
        wait_for(lambda: self.js("return " + predicate), predicate)

    def click(self, button):
        self.wait(f"el('{button}').getClientRects().length && !el('{button}').disabled")
        self.js(f"el('{button}').click()")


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
    for rel in ("icon", "mask-icon"):
        assert browser.js(f"""
            const link = document.querySelector('link[rel="{rel}"]');
            if (!link) return false;
            const icon = new Image();
            icon.src = link.href;
            return icon.decode().then(() => true, () => false);
        """), f"Cannot load dashboard {rel}"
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
    browser.click("cancel-pair")
    browser.wait("!el('pairing').open && el('notice').textContent.includes('No credentials')")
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
    print("Firefox dashboard checks passed")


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
    ], check=True, timeout=120)
