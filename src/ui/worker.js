// A pinned tab can open before the login job. Only intercept the initial
// navigation. Never cache private data or queue an API request for replay.
self.addEventListener("fetch", event => {
    const request = event.request;
    if (request.mode !== "navigate" || request.method !== "GET" ||
        request.url !== self.location.origin + "/") return;
    event.respondWith(fetch(request).catch(() => new Response(
        '<!doctype html><meta charset="utf-8"><meta http-equiv="refresh" content="5">' +
        '<title>synanc &middot; Waiting for dashboard</title>' +
        '<main style="margin:10vh auto;max-width:34rem;font:1rem/1.5 system-ui;color:#202f30">' +
        '<h1 style="font-family:Georgia,serif">synanc</h1>' +
        '<p>Waiting for the local dashboard. This tab will retry automatically.</p>' +
        '<p>If this continues, run <code>synanc ui</code> in Terminal to check the connection.</p></main>',
        { headers: { "Content-Type": "text/html; charset=utf-8", "Cache-Control": "no-store",
            "Content-Security-Policy": "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'" } }
    )));
});
