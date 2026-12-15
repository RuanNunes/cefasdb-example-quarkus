# CefasDB + Quarkus: webhook deduplication

A webhook receipt endpoint that stores the first delivery of each ID in [CefasDB](https://github.com/CefasDB/cefasdb-core). `attribute_not_exists(id)` makes the insert conditional, avoiding a read-before-write race. The endpoint maps the database's failed condition to HTTP 409.

## Run with Docker Compose

With Docker and Compose running, from this project directory:

```sh
docker compose up -d --build --wait
curl -fsS http://127.0.0.1:8082/readyz
```

The application waits for CefasDB to pass `/readyz`. The application's own `/readyz` returns HTTP 204 when the database is ready and HTTP 503 otherwise. It listens on `127.0.0.1:8082`; set `APP_PORT` to change the host port. Stop with `docker compose down`; data remains in the named volume. `docker compose down -v` also deletes that data.

The database image uses the checksum-verified CefasDB v0.9.4 release binary (Linux amd64/arm64), persistent storage, and a durable single-node profile inspired by CefasDB's `deploy/docker-compose.yml`. The database is only available on the Compose network.

## Run without Docker

Requires Java 21+ and Maven 3.9+. Download the `cefas-server` binary for your platform from the [CefasDB v0.9.4 release](https://github.com/CefasDB/cefasdb-core/releases/tag/v0.9.4) and start it in a separate terminal (Linux x86-64 shown):

```sh
chmod +x cefas-server-linux-amd64
./cefas-server-linux-amd64 -data ./demo-data -http 127.0.0.1:8080
```

```sh
mvn package
java -jar target/quarkus-app/quarkus-run.jar
```

Set `CEFAS_URL` to override the database URL. The application creates `quarkus_webhooks` on startup and listens on `127.0.0.1:8082`.

```sh
curl -i -H 'Content-Type: application/json' -d '{"id":"evt-01","type":"payment.received"}' http://127.0.0.1:8082/webhooks
curl -i -H 'Content-Type: application/json' -d '{"id":"evt-01","type":"payment.received"}' http://127.0.0.1:8082/webhooks
```

Expected on a clean database: HTTP 201 for the first request and HTTP 409 for the second. Change the ID to test another event. This demo only records receipts: it has no signature verification or delivery processing and should not be exposed publicly.
