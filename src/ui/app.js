const byId = id => document.getElementById(id);
const pairing = byId("pairing");
const keys = ["added", "changed", "missing"];
const pageSize = 8;
const pinned = location.protocol === "https:";
const pageRevision = document.documentElement.dataset.revision;
const browserKey = "synanc-browser";
const pairingUnknown = "Pairing result unavailable. Check the reader or revoke access if unsure.";
let checkResult = history.state?.checkResult;
let key = pinned ? null : location.hash.slice(1);
history.replaceState(null, "", "/");
try {
    if (pinned) key = localStorage.getItem(browserKey);
    else if (key) sessionStorage.setItem("session", key);
    else key = sessionStorage.getItem("session");
} catch {
    // A temporary dashboard can still use its original link.
}

let server = null;
let working = false;
let polling = false;
let generation = 0;
let filter = "all";
let page = 0;
let changes = [];
let scanning = false;
let expires = 0;
// Only the page that opened the code should keep it alive or cancel it.
let pairingId = null;
let closingPair = false;

function message(id, text = "") {
    byId(id).textContent = text;
    byId(id).hidden = !text;
}

function actionError(text, check = null) {
    checkResult = check;
    message("error", text);
}

async function api(action, options = {}, credential = key) {
    const enrolling = action === "authorize";
    const timed = ["status", "cancel", "pair-status", "pair-result"].includes(action);
    if (pinned && !enrolling && localStorage.getItem(browserKey) !== credential) {
        location.reload();
        throw new Error("Browser access changed.");
    }
    function disconnected() {
        if (pinned) {
            if (enrolling) throw new Error("Cannot reach the dashboard. Check the address in Terminal.");
            if (action === "status") throw new Error("Waiting for the local dashboard. Retrying automatically.");
            throw new Error("Connection lost. Check the result before trying again.");
        }
        throw new Error("Lost contact with the dashboard. Open synanc again to reconnect.");
    }
    const response = await fetch("/api/" + action, {
        method: "POST",
        headers: { Authorization: "Bearer " + credential, "Content-Type": "application/json" },
        credentials: "omit",
        redirect: "error",
        signal: timed ? AbortSignal.timeout(8000) : undefined,
        ...options
    }).catch(disconnected);
    if (pinned && response.status === 401) {
        if (enrolling) throw new Error("Code invalid or expired. Run synanc ui --pin --no-open for a new code.");
        if (localStorage.getItem(browserKey) === credential) localStorage.removeItem(browserKey);
        location.reload();
        throw new Error("Browser access revoked.");
    }
    if (response.status === 503) throw new Error("Dashboard busy. Try again in a moment.");
    if ([401, 403].includes(response.status)) throw new Error("Open synanc again for a fresh link.");
    if (response.status === 413) throw new Error("Edit files over 256 KiB in a text editor.");
    if (response.status === 408) throw new Error("The request timed out. Try again.");
    const result = await response.json().catch(disconnected);
    if (!response.ok) throw new Error(result.error);
    return result;
}

function refreshButtons() {
    const busy = working || !server;
    byId("pair").disabled = busy || server.status !== "ready" || server.loopback;
    byId("start").disabled = byId("stop").disabled = byId("revoke").disabled = busy;
    byId("cancel-pair").disabled = working;
    byId("scan").disabled = scanning || !server;
    byId("edit").disabled = busy || scanning;
    byId("scan").querySelector("span").textContent = scanning ? "Checking..." : "Rescan";
}

function duration(ms) {
    const seconds = Math.floor(ms / 1000);
    if (seconds < 60) return (ms / 1000).toFixed(1) + " s";
    const minutes = Math.floor(seconds / 60);
    if (minutes < 60) return minutes + " min " + seconds % 60 + " s";
    return Math.floor(minutes / 60) + " h " + minutes % 60 + " min";
}

function showProgress(observation) {
    const section = byId("reader-sync");
    section.hidden = !observation;
    if (!observation) return;
    const report = observation.report;
    const phases = {
        paths: "Checking reader paths", files: "Syncing files", moves: "Moving files", cleanup: "Cleaning up",
        complete: "Reader sync complete", stopped: "Reader sync stopped", failed: "Reader sync failed"
    };
    const received = new Date(observation.received_at * 1000);
    const terminal = !report.total;
    const stale = !terminal && Date.now() - received.getTime() > 30000;
    byId("reader-task").textContent = stale ? "Waiting for a reader update" : phases[report.phase];
    const count = byId("reader-count");
    count.hidden = terminal;
    const meter = byId("reader-meter");
    meter.hidden = terminal || stale || observation.overall_percent == null;
    if (!terminal) {
        count.textContent = report.position.toLocaleString() + " of " + report.total.toLocaleString();
    }
    if (!meter.hidden) meter.value = observation.overall_percent;
    const details = [duration(report.elapsed_ms) + " elapsed"];
    if (terminal || stale) {
        details.push("Last update " + received.toLocaleString());
    } else {
        if (!meter.hidden) details.unshift(observation.overall_percent + "% overall");
        if (report.percent != null) details.push(report.percent + "% of current file");
        const minutes = report.remaining_minutes;
        if (minutes != null) {
            const estimate = minutes < 60 ? minutes + " min" : Math.floor(minutes / 60) + " h " + minutes % 60 + " min";
            details.push((minutes <= 1 ? "Under 1 min" : "About " + estimate) + " left in this step");
        }
    }
    byId("reader-time").textContent = details.join(" \u00b7 ");
}

function showStatus(data) {
    const versions = data.versions;
    showProgress(versions?.progress);
    const info = byId("versions");
    info.hidden = !versions;
    if (versions) {
        info.textContent = "Server " + versions.server + " \u00b7 Sync v" + versions.protocol +
            (versions.reader ? " \u00b7 Last reader " + versions.reader : " \u00b7 Reader version unknown");
    }
    const missing = data.status === "missing";
    const different = data.library !== server?.library;
    server = missing ? null : data;
    byId("setup").hidden = !missing;
    byId("dashboard").hidden = missing;
    refreshButtons();
    if (missing) return;

    byId("name").textContent = data.library.split("/").pop() || "/";
    byId("path").textContent = data.library;
    const state = byId("state");
    state.textContent = { ready: "Ready", waiting: "Not ready", outdated: "Restart needed" }[data.status];
    state.classList.toggle("ready", data.status === "ready");
    byId("address").textContent = data.live || data.listen;
    // A startup scan can run for a long time before the service has a live listener.
    byId("start").hidden = Boolean(data.live);
    const address = data.live || data.listen;
    const network = address.startsWith("0.0.0.0:") ? "All IPv4 interfaces" :
        address.startsWith("[::]:") ? "All IPv6 interfaces" : data.loopback ? "This laptop only" : "One address";
    byId("network").textContent = network;
    let detail = "";
    if (data.status === "outdated") {
        detail = "An earlier installation is still running. Run synanc install to activate " + data.listen + ".";
    } else if (!data.live) {
        detail = "Starting or stopped. You can stop the service even while it checks the library.";
    } else if (data.loopback) {
        detail = "Pairing over Wi-Fi needs a network address. This listener is local to the laptop.";
    }
    message("detail", detail);
    if (different) {
        byId("files").textContent = byId("size").textContent = "-";
        byId("filters").hidden = byId("empty").hidden = byId("pager").hidden = true;
        byId("changes").replaceChildren();
        if (!scanning) scan();
    }
}

function showPairing(session) {
    if (session.pending) {
        message("pair-error");
        return;
    }
    if (session.code) {
        pairingId = session.id;
        message("pair-error");
        expires = Date.now() + session.remaining;
        byId("digits").textContent = session.code.slice(0, 4) + " " + session.code.slice(4);
        const host = server.hostname && server.listen.startsWith("0.0.0.0:")
            ? server.hostname + ".local" : "the laptop's Wi-Fi IP";
        byId("manual").textContent = "If Browse finds nothing, use " + host +
            " with temporary port " + session.port + ".";
        countdown();
        if (!pairing.open) pairing.showModal();
    } else {
        pairingId = null;
        pairing.close();
        setClosingPair(false);
        byId("digits").textContent = "";
        if (session.sent) message("notice", "Credentials sent. Finish setup on the reader.");
        if (session.cancelled) message("notice", "Pairing closed. No credentials were sent.");
        if (session.superseded || session.error) actionError(session.error || pairingUnknown, "pairing");
    }
}

function setClosingPair(closing) {
    closingPair = closing;
    byId("pair-steps").hidden = closing;
    byId("pair-wait").hidden = !closing;
    byId("cancel-pair").textContent = closing ? "Close" : "Cancel pairing";
    if (closing) byId("digits").textContent = "";
}

function countdown() {
    if (closingPair) return;
    const seconds = Math.max(0, Math.ceil((expires - Date.now()) / 1000));
    byId("time").textContent = Math.floor(seconds / 60) + ":" + String(seconds % 60).padStart(2, "0");
    if (!seconds) byId("digits").textContent = "Expired";
}

async function poll() {
    if (working || polling || !key) return;
    const before = generation;
    polling = true;
    try {
        if (pairingId) {
            const result = await api(closingPair ? "pair-result" : "pair-status", {
                body: JSON.stringify(pairingId)
            });
            if (before === generation) showPairing(result);
            return;
        }
        const data = await api("status");
        if (before === generation) {
            if (pinned && pageRevision !== data.dashboard &&
                !document.querySelector("dialog[open]") && !scanning && byId("recovery").hidden) {
                // Carry just the warning category across this reload. Server
                // errors can contain private paths and must stay out of history.
                if (checkResult) history.replaceState({ checkResult }, "");
                location.reload();
                return;
            }
            message("connection");
            showStatus(data);
        }
    } catch (error) {
        if (before === generation) {
            if (pairing.open) {
                message("pair-error", error.message);
                return;
            }
            message("connection", error.message);
            byId("state").textContent = "Unknown";
            showProgress(null);
            byId("state").classList.remove("ready");
            server = null;
            refreshButtons();
        }
    } finally {
        polling = false;
    }
}

async function act(action) {
    if (working) return;
    generation++;
    working = true;
    actionError();
    message("notice");
    message("pair-error");
    if (action === "cancel") setClosingPair(true);
    refreshButtons();
    try {
        const result = await api(action, action === "cancel" ? { body: JSON.stringify(pairingId) } : {});
        if (action === "pair" || action === "cancel") showPairing(result);
        if (action === "start") message("notice", "Start requested. The service checks the library at startup.");
        if (action === "stop") message("notice", "Stop requested. The service starts again at login.");
        if (action === "revoke") message("notice", "Access revoked. Pair each reader you still use.");
    } catch (error) {
        // Keep the session ID after a lost Cancel reply. Only check its
        // outcome, without repeating Cancel or renewing the code.
        if (pairing.open) message("pair-error", error.message);
        else actionError(error.message, "action");
    } finally {
        working = false;
        refreshButtons();
        if (action === "cancel" && !pairing.open) byId("pair").focus();
        if (action === "pair" && pairing.open) byId("cancel-pair").focus();
        poll();
    }
}

function confirmAction(action, title, consequence, label) {
    byId("question").textContent = title;
    byId("consequence").textContent = consequence;
    byId("proceed").textContent = label;
    byId("proceed").onclick = () => {
        byId("confirm").close();
        act(action);
    };
    byId("confirm").showModal();
}

function formatBytes(bytes) {
    const units = ["B", "KB", "MB", "GB", "TB", "PB"];
    let unit = 0;
    while (bytes >= 1000 && unit < units.length - 1) {
        bytes /= 1000;
        unit++;
    }
    return bytes.toLocaleString(undefined, { maximumFractionDigits: 1 }) + " " + units[unit];
}

async function scan() {
    scanning = true;
    refreshButtons();
    message("scan-error");
    try {
        const data = await api("scan");
        if (data.library !== server?.library) return;
        byId("files").textContent = data.files.toLocaleString();
        byId("size").textContent = formatBytes(data.bytes);
        const distribution = document.querySelector(".distribution");
        distribution.replaceChildren();
        for (const label of document.querySelectorAll(".legend [data-format]")) {
            const format = label.dataset.format;
            const count = data.formats[format];
            label.querySelector("b").textContent = count.toLocaleString();
            const bar = document.createElement("i");
            bar.dataset.format = format;
            bar.style.width = (data.files ? 100 * count / data.files : 0) + "%";
            distribution.append(bar);
        }
        changes = keys.flatMap(kind => data[kind].map(path => ({ kind, path })));
        document.querySelectorAll("[data-kind]").forEach(button => {
            const kind = button.dataset.kind;
            const count = kind === "all" ? changes.length : data[kind].length;
            button.querySelector("span").textContent = count.toLocaleString();
            button.disabled = !count;
        });
        filter = "all";
        page = 0;
        renderChanges();
        const time = new Date().toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
        message("checked", "Checked at " + time);
    } catch (error) {
        message("scan-error", "Scan failed. " + error.message);
    } finally {
        scanning = false;
        refreshButtons();
    }
}

function renderChanges() {
    const rows = filter === "all" ? changes : changes.filter(item => item.kind === filter);
    const offset = page * pageSize;
    const end = Math.min(rows.length, offset + pageSize);
    byId("filters").hidden = !changes.length;
    byId("empty").hidden = changes.length > 0;
    document.querySelectorAll("[data-kind]").forEach(button => {
        button.setAttribute("aria-pressed", button.dataset.kind === filter);
    });
    const list = byId("changes");
    list.replaceChildren();
    for (const { kind, path } of rows.slice(offset, end)) {
        const row = document.createElement("li");
        const name = document.createElement("bdi");
        name.textContent = path;
        const tag = document.createElement("b");
        tag.className = kind;
        tag.textContent = kind[0].toUpperCase() + kind.slice(1);
        row.append(name, tag);
        list.append(row);
    }
    byId("pager").hidden = rows.length <= pageSize;
    byId("prev").disabled = !page;
    byId("next").disabled = end >= rows.length;
    byId("pager").querySelector("span").textContent = (offset + 1) + " - " + end + " of " + rows.length;
}

const editor = byId("editor");
const rules = byId("rules");
let original;
let lineEnding;
let revision;

byId("edit").onclick = async () => {
    message("rules-error");
    message("notice");
    actionError();
    const library = server.library;
    working = true;
    refreshButtons();
    try {
        const file = await api("rules");
        revision = file.revision;
        lineEnding = file.text.includes("\r\n") ? "\r\n" : "\n";
        rules.value = file.text;
        original = rules.value;
        byId("rules-path").textContent = library + "/.synancignore";
        byId("save").disabled = true;
        editor.showModal();
    } catch (error) {
        actionError(error.message);
    } finally {
        working = false;
        refreshButtons();
    }
};
rules.oninput = () => {
    byId("save").disabled = rules.value === original;
};
byId("cancel-edit").onclick = () => editor.close();
byId("dismiss").onclick = () => {
    byId("recovery").hidden = true;
    byId("backups").replaceChildren();
    byId("edit").focus();
};
editor.oncancel = event => {
    if (rules.readOnly) event.preventDefault();
};
editor.onclose = () => byId("edit").focus();
byId("save").onclick = async () => {
    message("rules-error");
    byId("save").disabled = byId("cancel-edit").disabled = rules.readOnly = true;
    try {
        const text = rules.value.replaceAll("\n", lineEnding);
        const saved = await api("save-rules", { body: JSON.stringify({ text, revision }) });
        editor.close();
        if (saved.backup) {
            const path = document.createElement("li");
            path.textContent = saved.backup;
            byId("backups").append(path);
            byId("recovery").hidden = false;
        } else {
            message("notice", "Ignore rules saved. The next sync will use them.");
        }
        scan();
    } catch (error) {
        message("rules-error", error.message);
        rules.focus();
    } finally {
        byId("save").disabled = byId("cancel-edit").disabled = rules.readOnly = false;
    }
};

byId("filters").onclick = event => {
    const button = event.target.closest("button");
    if (!button) return;
    filter = button.dataset.kind;
    page = 0;
    renderChanges();
};
byId("next").onclick = () => { page++; renderChanges(); };
byId("prev").onclick = () => { page--; renderChanges(); };
byId("scan").onclick = scan;
byId("pair").onclick = () => act("pair");
byId("cancel-pair").onclick = () => {
    if (closingPair) {
        generation++;
        showPairing({ error: "Delivery unconfirmed. Check the reader or revoke access if unsure." });
    } else {
        act("cancel");
    }
};
pairing.oncancel = event => {
    event.preventDefault();
    byId("cancel-pair").click();
};
byId("start").onclick = () => act("start");
byId("stop").onclick = () => {
    confirmAction("stop", "Stop the reader service?",
        "This stops startup checks and active transfers. The service starts again at login or when you start it here.",
        "Stop service");
};
byId("revoke").onclick = () => confirmAction("revoke", "Revoke access for all readers?",
    "Every reader will need to pair again. Transfers already authorized can finish. " +
    "Copies on the readers stay in place.", "Revoke all readers");
byId("back").onclick = () => byId("confirm").close();
byId("help").onclick = () => byId("guide").showModal();
byId("done").onclick = () => byId("guide").close();
window.addEventListener("pagehide", () => {
    if (pairingId && !closingPair) {
        api("cancel", { body: JSON.stringify(pairingId), keepalive: true }).catch(() => {});
    }
});

async function rememberBrowser() {
    const input = byId("browser-code");
    const code = input.value.trim();
    if (!/^[A-Za-z0-9_-]{43}$/.test(code)) {
        message("access-error", "Paste the whole browser code from Terminal.");
        input.focus();
        return;
    }
    byId("remember").disabled = input.disabled = true;
    message("access-error");
    try {
        const { token } = await api("authorize", {}, code);
        try {
            localStorage.setItem(browserKey, token);
        } catch {
            throw new Error("Allow site storage in Firefox, then request a new browser code.");
        }
        input.value = "";
        location.reload();
    } catch (error) {
        message("access-error", error.message);
        byId("remember").disabled = input.disabled = false;
        input.select();
    }
}

if (pinned) {
    byId("session-info").hidden = true;
    byId("pin-info").hidden = false;
    window.addEventListener("storage", event => {
        if (event.key === browserKey || event.key === null) location.reload();
    });
    if (!key) {
        byId("overview").hidden = true;
        byId("authorize").hidden = false;
        byId("remember").onclick = rememberBrowser;
        byId("browser-code").onkeydown = event => {
            if (event.key === "Enter" && !event.target.disabled) rememberBrowser();
        };
        byId("browser-code").focus();
    } else {
        if (checkResult === "pairing") message("error", pairingUnknown);
        if (checkResult === "action") {
            message("error", "The dashboard was updated. Check the result of your last action before trying again.");
        }
        const unavailable = () => message("notice",
            "If Firefox starts before synanc, reload this tab once the dashboard is running.");
        if (navigator.serviceWorker) navigator.serviceWorker.register("/worker.js").catch(unavailable);
        else unavailable();
    }
} else if (!key) {
    message("error", "This dashboard needs a private link. Open synanc again.");
}
if (key) {
    poll();
    setInterval(() => {
        if (pairing.open) {
            countdown();
            poll();
        }
    }, 1000);
    setInterval(() => { if (!pairing.open) poll(); }, 5000);
}
