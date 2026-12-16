# The API every location's service runs, as a GraalVM native image: `api.native.image` stages the
# executable (`mill api.native.nativeImage`) and the migrations' scripts beside this file, and a
# release (`ci.run`) deploys it. `api.Dockerfile` is the same server on a JVM, which the local suites
# and `mcp.dev` deploy.
#
# Ubuntu for its glibc, which the executable links dynamically: it asks for 2.34 at most, and 24.04
# has 2.39. No JRE: nothing here runs on a JVM.
FROM ubuntu:24.04
WORKDIR /app
COPY api api
# Flyway lists this directory where a JVM would list the classpath, which a native image does not
# have (`Migrate.Source`); the migrations that are classes are compiled into the executable.
COPY db/migration db/migration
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
