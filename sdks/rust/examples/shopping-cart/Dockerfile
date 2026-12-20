# The image for a service hosted as a process: one static executable, which the platform runs beside its
# sidecar. Built from sdks/rust, where the crate is: docker build -f examples/shopping-cart/Dockerfile .
FROM rust:1.99.1-alpine AS build
WORKDIR /src
COPY . .
ARG FEATURES=
# A cache for each architecture: two built at once would copy out one another's executable.
ARG TARGETARCH
RUN --mount=type=cache,id=registry-$TARGETARCH,target=/usr/local/cargo/registry \
    --mount=type=cache,id=target-$TARGETARCH,target=/src/target \
    cargo build --locked --release -p shopping-cart --bin shopping-cart --features "$FEATURES" && \
    cp target/release/shopping-cart /service

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /service /service
ENV ANKKA_PROCESS_PORT=9010
USER nonroot
ENTRYPOINT ["/service"]
