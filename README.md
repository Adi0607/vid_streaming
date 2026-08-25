# Distributed VOD Streaming Platform

A video-on-demand backend that accepts an upload, transcodes it into adaptive-bitrate HLS
on background workers, and serves the segments through a caching reverse proxy.

Built to exercise the parts of backend engineering that only show up under asynchrony and
load: message queues, worker scaling, retry and dead-letter handling, cache invalidation,
and measured performance.

---

## Architecture

```mermaid
flowchart LR
    client([Client])

    subgraph edge["Edge"]
        nginx["Nginx<br/>reverse proxy + HLS cache"]
    end

    subgraph app["Application — same image, two profiles"]
        api["API<br/>Spring Boot :8080<br/>profile: api"]
        worker["Worker xN<br/>FFmpeg :8081 actuator<br/>profile: worker"]
    end

    subgraph data["Data"]
        pg[("PostgreSQL<br/>source of truth")]
        redis[("Redis<br/>status cache")]
        mq{{"RabbitMQ<br/>video.transcode + DLQ"}}
        minio[("MinIO<br/>originals + HLS")]
    end

    subgraph obs["Observability"]
        prom["Prometheus"]
        graf["Grafana"]
    end

    client -->|"POST /api/videos/upload"| nginx
    client -->|"GET /hls/**"| nginx
    nginx -->|"API traffic"| api
    nginx -->|"cache MISS only"| minio

    api --> pg
    api --> redis
    api -->|"publish"| mq
    api -->|"raw upload"| minio

    mq -->|"consume, prefetch=1"| worker
    worker --> minio
    worker --> pg
    worker --> redis

    prom -->|"scrape /prometheus"| api
    prom -->|"DNS SD"| worker
    graf --> prom
```

Nine containers. The API and workers are **the same image** run under different Spring
profiles — one deployable artifact, two roles.

### Upload path

```
POST /api/videos/upload
  ├─ validate (title, non-empty file, extension allowlist)   → 400 fast, before side effects
  ├─ INSERT videos (status=PENDING)                          → tx 1, yields a UUID
  ├─ PUT  minio: originals/{uuid}/original.{ext}             → key derived from UUID, never
  │                                                             from the client filename
  ├─ UPDATE videos SET original_path                         → tx 2
  └─ publish TranscodeMessage → exchange "videos"
       └─ returns 200 {status: PENDING} immediately
```

The response does not wait for transcoding. Clients poll `GET /api/videos/{id}`.

### Worker path

```
video.transcode ──> worker ──> download original
                               ├─ FFmpeg: one decode, two renditions (720p + 360p)
                               ├─ upload HLS segments + playlists to MinIO
                               ├─ UPDATE videos SET status=READY, hls_path
                               └─ evict Redis cache entry

on failure: 3 attempts, 2s → 4s → 8s backoff
            └─ still failing ──> RepublishMessageRecoverer
                                  └─> videos.dlq ──> DeadLetterListener ──> status=DEAD
```

Retry and dead-lettering live in the broker and a dedicated listener, not scattered through
the worker. The worker only implements the happy path; the terminal `DEAD` decision has
exactly one owner.

### Playback path

```
HLS.js ──> GET /hls/{id}/master.m3u8 ──> Nginx ──(MISS)──> MinIO
       ──> GET /hls/{id}/720p_002.ts ──> Nginx ──(HIT)───> served from cache
```

`.ts` segments are immutable, so they are cached for a year; `.m3u8` playlists for an hour.

---

## Performance

Measured with k6 on an Apple M3 / 8 GB laptop, everything in Docker Compose. 100 VUs peak,
3-minute ramp, one 30 s 720p source video.

The comparison is between two Nginx configs that differ **only** in caching directives —
`nginx-nocache.conf` is generated from `nginx.conf` by disabling `proxy_cache`, so no other
variable moves.

| Metric | Cache OFF | Cache ON | Change |
|---|---|---|---|
| Requests | 38,830 | 39,015 | — |
| Throughput | 215.4/s | 216.4/s | unchanged |
| Median | 3.44 ms | 2.37 ms | −31% |
| p90 | 10.06 ms | 8.33 ms | −17% |
| p95 | 13.93 ms | 12.15 ms | −13% |
| **Max** | 176.9 ms | 74.4 ms | **−58%** |
| Cache hit rate | 0% | **100%** | — |
| Errors | 0% | 0% | — |

**What this does and does not show.** The defensible results are complete origin offload —
with caching on, MinIO served *zero* segment requests — and tail latency cut by more than
half, which is where a caching layer actually earns its place.

The p95 improvement is deliberately reported as small rather than dressed up. Two properties
of this environment cap it:

1. **Origin is loopback.** Nginx and MinIO are containers on one host, so a cache MISS costs
   almost nothing. A CDN's real value is avoiding a WAN round-trip and shielding an origin
   with finite capacity; neither pressure exists here.
2. **The test is load-generator-bound.** Each iteration sleeps 1 s, capping 100 VUs near 43
   iterations/s no matter how fast the backend is. Identical throughput in both runs is the
   proof — the server was never saturated, so this measures idle latency, not capacity.

Honest numbers on the wrong-shaped test are worth more than flattering ones. Getting a
capacity result requires removing think-time to saturate the origin, and a deployment where
origin latency is real.

### Reproducing

```bash
# baseline — caching disabled
NGINX_CONF=nginx-nocache.conf docker compose up -d --force-recreate nginx
docker compose exec nginx sh -c 'rm -rf /var/cache/nginx/*'
VIDEO_ID=<uuid> k6 run --no-thresholds load-tests/watch-test.js

# cached
docker compose up -d --force-recreate nginx
VIDEO_ID=<uuid> k6 run load-tests/watch-test.js
```

Resource footprint under load, useful for sizing: the nine containers total **~1.5 GB**
(api 368 MB, worker 358 MB, grafana 326 MB, rabbitmq 154 MB, minio 152 MB, postgres 61 MB,
prometheus 39 MB, redis 10 MB, nginx 9 MB).

---

## Engineering decisions

**UUID primary keys** — generated in Java via `@PrePersist`. They can be minted before the
row exists, they don't leak row counts, and they stay valid if the data is ever sharded.

**Flyway owns the schema; Hibernate is `ddl-auto: validate`.** Two systems writing the same
schema is how migrations silently diverge. Only the API runs migrations — workers start with
Flyway disabled, so N workers don't race on startup.

**No `@Transactional` around upload.** FFmpeg can run for minutes; holding a Postgres
connection that long would drain the pool under any real concurrency. Each `save()` is its
own short transaction.

**`open-in-view: false`** — otherwise Hibernate keeps a connection open through view
rendering, which hides N+1 queries and wastes pool slots.

**Cache only terminal state.** `@Cacheable` carries `unless = "#result.status() != 'READY'"`.
Caching `PENDING` or `PROCESSING` for five minutes would freeze a polling client on stale
status. `READY` is immutable once set, and is the hot path worth keeping off Postgres.

**FFmpeg stderr is drained on its own thread.** FFmpeg writes progress continuously; if the
64 KB pipe buffer fills, it blocks forever and takes the worker with it. There is also a
30-minute timeout with `destroyForcibly`, and a JVM shutdown hook so a dying JVM doesn't
orphan the process.

**Single-pass, dual-output transcode.** `filter_complex split` decodes once and emits both
renditions, roughly twice as fast as two FFmpeg invocations. A 30 s 720p clip transcodes in
**2.8 s**.

**Profiles decide what exists, not config flags.** Setting `auto-startup: false` failed to
stop the API consuming messages, because a custom listener-container factory bypasses Boot's
auto-configuration. `@Profile("worker")` works because the bean is simply never created.
The controllers are `@Profile("api")` for the same reason — the worker runs Tomcat purely so
Actuator can expose `/prometheus`, and has no API surface at all.

**Prometheus discovers workers by DNS, not a static target.** `--scale worker=N` gives each
replica its own IP behind one DNS name; a static target would scrape whichever replica DNS
happened to return and silently miss the rest.

**Virtual threads** (`spring.threads.virtual.enabled`) — Java 21, and the workload is
I/O-bound, which is exactly the case they suit.

---

## Running it

Requires Docker only — the JDK and FFmpeg live inside the images.

```bash
docker compose up --build          # ~2 min first run
curl http://localhost/health
```

```bash
# register, upload, poll, watch
TOKEN=$(curl -s -X POST http://localhost/auth/register \
  -H 'Content-Type: application/json' \
  -d '{"username":"demo","password":"password123"}' | jq -r .token)

ID=$(curl -s -X POST http://localhost/api/videos/upload \
  -H "Authorization: Bearer $TOKEN" \
  -F "title=Demo" -F "file=@your-video.mp4" | jq -r .id)

curl -s http://localhost/api/videos/$ID          # PENDING → PROCESSING → READY
open "http://localhost/watch.html?id=$ID"
```

Scale workers and watch the queue drain in parallel:

```bash
docker compose up -d --scale worker=3
```

| Service | URL | Credentials |
|---|---|---|
| App (via Nginx) | http://localhost | — |
| RabbitMQ | http://localhost:15672 | vidstream / vidstream |
| MinIO | http://localhost:9001 | vidstream / vidstream123 |
| Grafana | http://localhost:3000 | admin / admin |
| Prometheus | http://localhost:9090 | — |

Uploads are JWT-protected; playback and status reads are public.

---

## Stack

Java 21 · Spring Boot 3.5 · PostgreSQL 16 · Redis 7 · RabbitMQ 3 · MinIO · FFmpeg · Nginx ·
Prometheus · Grafana · Docker Compose · k6

## Not built

Recommendations, payments, mobile clients, social features, and live streaming are out of
scope. The storage and delivery layers were kept live-streaming-friendly, but nothing was
built speculatively for it.
