# The Rust example's image as a developer's is built: against the crate at a released version, so the
# process says that version when it is deployed. SidecarClusterSuite stages the context: sdks/rust,
# and `main.rs` in place of the example's. The stages are the example's own Dockerfile's.
FROM rust:1.99.1-alpine AS build
ARG SDK_VERSION
WORKDIR /src
COPY . .
RUN sed -i "s/^version = \"0.0.0\"/version = \"${SDK_VERSION}\"/" ankka/Cargo.toml
# A cache for each architecture: two built at once would copy out one another's executable.
ARG TARGETARCH
RUN --mount=type=cache,id=registry-$TARGETARCH,target=/usr/local/cargo/registry \
    --mount=type=cache,id=target-$TARGETARCH,target=/src/target \
    cargo build --release -p shopping-cart --bin shopping-cart && cp target/release/shopping-cart /cart

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /cart /cart
ENV ANKKA_PROCESS_PORT=9010
USER nonroot
ENTRYPOINT ["/cart"]
