FROM rust:1.97-slim AS build
WORKDIR /src
COPY Cargo.toml Cargo.lock ./
COPY src ./src
RUN cargo test --release && cargo build --release

FROM debian:trixie-slim
COPY --from=build /src/target/release/i2c /usr/local/bin/i2c
ENTRYPOINT ["i2c"]
CMD ["--help"]
