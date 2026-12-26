# synanc sync protocol v1

The server and reader ship independently. Release numbers identify software for diagnosis.
Both programs can sync as long as they share a safe protocol. A UI change, performance
improvement or local SQLite migration by itself requires no update on the other machine.
Pairing has a separate version. The management dashboard is local to the laptop.

## One manual sync

The reader fetches the manifest and books with authenticated HTTPS GET requests.
It can also post progress for the local dashboard. It checks the validity dates and
SHA-256 pin of the server's leaf certificate before sending the bearer token. Neither
redirects nor discovery records can change the trusted certificate. Credentials and
library identity survive ordinary updates. Do not require pairing again just because a
release number changed.

1. Fetch `/v1/manifest` once. The server checks its bound source, walks it and returns a
   complete UTF-8 JSON snapshot. A failed scan is an error. Never turn an error into an
   empty snapshot, which would authorize removal of every managed copy.
2. Check the protocol and library identity before applying the snapshot. The reader
   validates paths, recovers any interrupted operation, then compares with its own index.
3. For each required payload, fetch `/v1/blobs/<sha256>`. The response is the raw file.
   Check its length and SHA-256 while writing to staging. Publish only verified bytes.
   Finish downloads before retiring old paths. Retry with a new snapshot after a failure.

A successful GET has HTTP status 200. Every request needs `Authorization: Bearer`
followed by a space and the unpadded base64url token. HTTP 401 means the credential is
missing or invalid. A blob can disappear from the latest scan (404) or change on disk
(409). A server or scan failure can return 503. A connection error, a pin failure or a
missing blob says nothing about protocol compatibility.

For an authenticated request to an unsupported `/vN/manifest`, the server returns
HTTP 406 and advertises its supported protocol in `Synanc-Sync-Version: 1`. A reader
that only supports an older protocol needs updating. If the laptop only supports an
older protocol, update the laptop. Older servers can return 404 instead, which by
itself does not establish a version mismatch.

## Manifest

```json
{
    "version": 1,
    "library": "0123456789abcdef0123456789abcdef",
    "files": [
        {
            "path": "Reference/Atlas.epub",
            "size": 3,
            "sha256": "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
        }
    ],
    "ignored": ["Drafts/Outline.txt"]
}
```

All four top-level fields are required. The integer `version` is 1. The stable `library`
identifier is 32 lowercase hex digits. A different identifier cannot take over an existing
destination. Each file has a relative NFC path, a nonnegative integer byte count and a 64-digit
lowercase SHA-256 digest. Paths use slash separators. Reject empty, dot, dot-dot and NUL
components, duplicate names, file/directory conflicts, collisions on the destination
volume and names inside the reserved staging directory. Different paths can share bytes.

The server sends the original NFC names. Android readers from 0.2.2 translate restricted
characters locally in every path component (see [Names on Android](README.md#names-on-android)).
Check for collisions after translation and any volume-specific case folding, including
collisions between directory names with different children. The reader index and journal
use local paths. An ignored name protects both its original and translated spellings.
Blob requests still identify content by digest.

Validate the complete snapshot before replacing a working pairing or recovering an interrupted
sync. Ignored paths obey the same relative path and Unicode rules. Reject repeated manifest
or file fields and repeated entries in either list. A malformed list cannot authorize removals.

On the manifest request the reader can send `Synanc-Reader-Version: 0.2.0`. The server
can include a top-level `"server_version": "0.2.0"` in the JSON. These optional strings
are for display only. Ignore missing or malformed release numbers. Neither release
number participates in authentication or protocol selection.

The server lists regular files except the root `.synancignore` and paths excluded by its
rules. It does not follow symlinks. Empty directories have no representation. The reader
must distinguish three cases.

- A listed path is authoritative. On first contact the reader can adopt a matching local
  file or replace a differing one. Later it can trust previously installed digests unless
  asked to recheck. A verified obsolete copy can satisfy a move to a vacant target.
- `ignored` lists previously known paths now excluded by the rules, including excluded
  ancestors' descendants. These are paths, not patterns. Leave those local files in place
  and forget their ownership. An offline reader may have missed intervening scans, so
  keep the names on the server even after a source disappears. A path cannot appear in
  both lists.
- A managed file absent from both lists can be removed. An unrelated reader-only file,
  including a sidecar, stays put. A planned addition alone does not establish ownership.

Completed operations can survive an interrupted sync. No batch-wide rollback is promised.
An upgrade must preserve the reader's ownership records and recovery journal, including
the distinction between a staged replacement and a published book.

## Optional progress

A managed server can include `Synanc-Sync-Id` in a successful manifest response. The value is
16 lowercase hexadecimal digits. Only report progress when that header is present and valid.
Older readers can ignore it. Each new manifest supersedes the previous ID. The ID correlates
reports with a run. It grants no access.

Send an empty HTTPS `POST /v1/progress` with the same pin and bearer token as the manifest,
the returned `Synanc-Sync-Id` and a `Synanc-Progress` header containing at most 256 bytes
of JSON. Send a single object with a string phase and integer measurements. Omit unavailable
measurements. Do not send nulls or duplicate fields. A reader checking the third of 100 files could send
`{"phase":"files","elapsed_ms":8190,"position":3,"total":100,"remaining_minutes":7,"percent":35}`.

- `elapsed_ms` counts milliseconds since the user started this sync.
- During `paths`, `files`, `moves` or `cleanup`, `position` is the current item, starting at 1.
  `total` counts the work in this step. Omit `remaining_minutes` until measurements from this
  step support an estimate. Optional `percent` describes the current file operation (0 to 100).
- The optional **separate header** `Synanc-Overall-Percent` gives the percentage of work
  finished across all steps as one or two decimal digits (0 to 99). Older servers can ignore
  the header. Once supplied, include it in each active report. The server rejects decreases
  in elapsed time or overall progress within a run. Omit the header on final reports.
- A final report contains just `elapsed_ms` and a phase of `complete`, `stopped` or `failed`.
  The service retires the ID on receipt. Never include paths, digests or exception text.

The service replies with 204 on success, 400 for malformed reports or 409 if it cannot
accept the observation for the current run. Reporting is best effort. A missing or failed
report must never stop a sync or authorize any change to the source, destination or index.
The dashboard reads only the latest observation from the private service status record.

## Evolution

Ignore unknown optional fields in manifest JSON. Progress reports have a closed set of
fields so unexpected reader data cannot enter the status record. Add a manifest field to
v1 only when ignoring it leaves the old behavior safe and correct. A new mandatory meaning,
different digest algorithm, partial listing or change in deletion semantics requires a
different protocol. A flag in a v1 manifest cannot protect a reader that predates that flag.

Keep serving safe v1 snapshots during a transition where possible. For a future v2,
first ship a reader that can still use v1 and a server that can still serve v1. Exercise
both mixed pairs before retiring v1. If no safe version is shared, stop before changing
reader files or replacing a working pairing. Tell the user which side needs updating.
Never weaken authentication or silently interpret a newer manifest as v1.

## Pairing

The temporary socket uses the greeting `synanc-pair-v1`. The shared pairing crate defines
the CPace messages, key confirmation and authenticated delivery of the HTTPS port and
credential. The credential encodes the 32-byte certificate pin followed by the 16-byte
token as 64 unpadded base64url characters. The reader checks an authenticated manifest
before saving a new pairing. An existing pairing does not use the temporary socket on
subsequent syncs. Changes to the pairing exchange need their own interoperability tests.
