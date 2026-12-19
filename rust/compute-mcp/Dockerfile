FROM rust:1.97-slim AS build
WORKDIR /src
COPY Cargo.toml Cargo.lock ./
COPY src ./src
COPY templates ./templates
COPY profiles ./profiles
COPY rules ./rules
COPY processors ./processors
COPY models ./models
RUN cargo test --release && cargo build --release

FROM debian:trixie-slim
COPY --from=build /src/target/release/compute-mcp /usr/local/bin/compute-mcp
EXPOSE 8000
CMD ["compute-mcp"]
