# Your process, nothing else: the platform runs the sidecar beside it in the same pod.
# One static executable, built for the musl target, so the image that runs it holds no C library and no
# shell. The compiler runs on the machine that builds and compiles for the architecture asked for, so
# neither is emulated; clang compiles what a dependency has in C.
FROM --platform=$BUILDPLATFORM rust:1.99.1-alpine AS build
RUN apk add --no-cache clang llvm
WORKDIR /src
COPY . .
# The caches hold the dependencies between builds; what is built is copied out of them. Each
# architecture has its own: two built at once would otherwise write over one another's.
ARG TARGETARCH
RUN --mount=type=cache,id=registry-$TARGETARCH,target=/usr/local/cargo/registry \
    --mount=type=cache,id=target-$TARGETARCH,target=/src/target \
    case "$TARGETARCH" in amd64) arch=x86_64 ;; arm64) arch=aarch64 ;; \
      *) echo "no Rust target is named here for $TARGETARCH" >&2; exit 1 ;; esac && \
    target="$arch-unknown-linux-musl" && rustup target add "$target" && \
    if [ "$arch" != "$(uname -m)" ]; then export TARGET_CC=clang TARGET_AR=llvm-ar \
      "CARGO_TARGET_$(echo "$target" | tr a-z- A-Z_)_LINKER=rust-lld"; fi && \
    cargo build --release --target "$target" && cp "target/$target/release/{{module}}" /service

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /service /service
# The port the sidecar dials, on loopback inside the pod.
ENV ANKKA_PROCESS_PORT=9010
USER nonroot
ENTRYPOINT ["/service"]
