# Your process, nothing else: the platform runs the sidecar beside it in the same pod.
# Alpine's Rust builds one static executable, so the image that runs it holds no C library and no shell.
FROM rust:1.99.1-alpine AS build
WORKDIR /src
COPY . .
# The caches hold the dependencies between builds; what is built is copied out of them. Each
# architecture has its own: two built at once would otherwise write over one another's.
ARG TARGETARCH
RUN --mount=type=cache,id=registry-$TARGETARCH,target=/usr/local/cargo/registry \
    --mount=type=cache,id=target-$TARGETARCH,target=/src/target \
    cargo build --release && cp target/release/{{module}} /service

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /service /service
# The port the sidecar dials, on loopback inside the pod.
ENV ANKKA_PROCESS_PORT=9010
USER nonroot
ENTRYPOINT ["/service"]
