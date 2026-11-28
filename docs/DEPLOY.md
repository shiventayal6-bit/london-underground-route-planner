# Deployment

## Render Blueprint

The repo includes a Docker-based Render Blueprint. Deploy it this way:

1. Push the project to a GitHub repository.
2. In Render, choose **New → Blueprint** and connect that repository.
3. Render reads [`render.yaml`](../render.yaml), builds the Dockerfile, and creates the `london-journey-planner` web service.
4. Wait for the build and deploy to finish. Render checks `/health/ready`; the server reads Render's `PORT` environment variable.
5. Optionally add `TFL_APP_KEY` in the service's environment settings. The app starts without it. `INTERCHANGE_PENALTY_SECONDS` defaults to `180` and can be changed in the same settings.
6. Open the service URL. If TfL is unreachable, the bundled snapshot keeps the app ready and the UI identifies the snapshot as stale.

The blueprint writes a refreshed snapshot under `/tmp`, which is ephemeral on Render. After an instance replacement it starts from the snapshot bundled in the JAR, then refreshes from TfL. For a persistent refreshed snapshot, attach a Render persistent disk and set `SNAPSHOT_PATH` to a path under its mount directory.

## Docker Compose

With Docker installed, run:

```sh
docker compose up --build
```

The multi-stage image builds the frontend and fat JAR, then runs the JAR as a non-root user. The Compose service stores its snapshot in the named `planner-data` volume and publishes port 8080 by default. Override the host/container port with `PORT`, or provide `TFL_APP_KEY` in the environment.

## Local production JAR

```sh
make build
make run
```

This uses JDK 21 and Node 24.13 or newer. `make run` builds the frontend into the JAR and serves the UI and API from the same process.
