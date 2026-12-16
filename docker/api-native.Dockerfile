# syntax=docker/dockerfile:1
#
# The API every location's service runs, as a GraalVM native image, compiled here: the first stage
# builds `mill api.native.nativeImage` in the repository's own development shell (devenv, on Nix),
# and the second puts the executable on Ubuntu. `api.native.image` builds it with the repository as
# its context, and a release (`ci.run`) deploys it. `api.Dockerfile` is the same server on a JVM,
# packaged from a jar Mill built outside, which the local suites and `mcp.dev` deploy.
#
# Compiled here rather than packaged: the toolchain is the development shell's whatever machine runs
# the build, and every release builds this image, so a Dockerfile that stopped building would stop
# that release rather than rot unnoticed.

FROM nixos/nix:2.32.8 AS nix

# Ubuntu with Nix on it, as the machines this is developed on: Mill runs JVMs it downloads — its
# own, and GraalVM's — which are generic Linux binaries asking for the system's dynamic loader and
# libz, which Ubuntu has and a NixOS-like image does not. Nix is the official image's, copied rather
# than installed, and configured as that image is: outside a sandbox, building as its own build
# users rather than as root, which a build could otherwise leave its home directory behind as.
FROM ubuntu:24.04 AS build
COPY --from=nix /nix /nix
RUN groupadd --system nixbld \
    && for i in $(seq 1 32); do \
         useradd --system --gid nixbld --groups nixbld --home-dir /var/empty \
           --shell /usr/sbin/nologin --comment "Nix build user $i" "nixbld$i"; \
       done \
    && mkdir -p /etc/nix \
    && printf '%s\n' 'build-users-group = nixbld' 'sandbox = false' \
         'experimental-features = nix-command flakes' > /etc/nix/nix.conf \
    && ln -s /nix/var/nix/profiles/default /root/.nix-profile
ENV USER=root \
    PATH=/root/.nix-profile/bin:/nix/var/nix/profiles/default/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin \
    NIX_SSL_CERT_FILE=/nix/var/nix/profiles/default/etc/ssl/certs/ca-bundle.crt \
    SSL_CERT_FILE=/nix/var/nix/profiles/default/etc/ssl/certs/ca-bundle.crt \
    GIT_SSL_CAINFO=/nix/var/nix/profiles/default/etc/ssl/certs/ca-bundle.crt
# devenv at the version the repository is developed with.
RUN nix profile install --accept-flake-config github:cachix/devenv/v2.1.2
WORKDIR /src
# The shell alone first, on a layer of its own: it changes with these three files, not with the code.
COPY devenv.nix devenv.yaml devenv.lock ./
RUN devenv shell -- true
COPY . .
# The caches outlive the layer — Mill's dependencies, npm's, and Mill's output — so a build compiles
# what changed since the last. The linker is Nix's, which names Nix's dynamic loader and library
# paths: the executable's copy names the standard loader instead, which Ubuntu has.
RUN --mount=type=cache,target=/root/.cache/coursier \
    --mount=type=cache,target=/root/.cache/mill \
    --mount=type=cache,target=/root/.npm \
    --mount=type=cache,target=/src/out \
    devenv shell -- sh -c ' \
      mill --no-daemon --jobs 2 api.native.nativeImage \
      && mkdir -p /dist/db/migration \
      && cp out/api/native/nativeImage.dest/native-executable /dist/api \
      && patchelf --set-interpreter /lib64/ld-linux-x86-64.so.2 --remove-rpath /dist/api \
      && cp platform/resources/db/migration/*.sql /dist/db/migration/'

# Ubuntu for its glibc, which the executable links dynamically: it asks for 2.34 at most, and 24.04
# has 2.39. No JRE: nothing here runs on a JVM.
FROM ubuntu:24.04
WORKDIR /app
COPY --from=build /dist/api api
# Flyway lists this directory where a JVM would list the classpath, which a native image does not
# have (`Migrate.Source`); the migrations that are classes are compiled into the executable.
COPY --from=build /dist/db/migration db/migration
ENV MIGRATIONS_DIR=/app/db/migration
# Written to when a location overrides an asset; the directory has to exist before the first write
# rather than after it.
RUN mkdir -p /etc/captal
EXPOSE 8080

ARG SERVER_DEV_ENDPOINTS=false
ENV SERVER_DEV_MODE=false
ENV SERVER_DEV_ENDPOINTS=${SERVER_DEV_ENDPOINTS}
ENV SERVER_HOST=0.0.0.0
ENV SERVER_PORT=8080

# The JVM's options are the executable's arguments, since no `java` reads `JAVA_TOOL_OPTIONS` here.
#
# - The heap is capped well under the task's 512 MiB: the executable's code and image heap take
#   about 200 MiB of their own.
# - DNS cache TTL tuning for Fargate and ECS service discovery. A positive lookup is cached for 30
#   seconds by default and negatives for 10. rqlite is reached through a service-discovery name whose
#   answer changes when its task rotates — a redeploy, an OOM kill — and the client stays pinned to
#   an address that is gone. Five seconds with no negative caching lets this heal on its own.
#
# The server migrates its schema itself before it serves, under `Migrate.Lock`: every location runs
# this image, so a fleet redeploy is one migrator per location against one history table.
CMD ["/app/api", "-Xmx192m", "-Xss4m", "-Dnetworkaddress.cache.ttl=5", "-Dnetworkaddress.cache.negative.ttl=0"]
