---
name: review-slow-cluster
description: Use when a portal, the guest API or the backoffice is slow or failing in production and you need to find why — health, ECS, CPU and memory, rqlite, the locks, the change feed, traces and logs, in order. Triggers on "cluster lento", "la API va lenta", "el backoffice va lento", "slow cluster", "portal slow", "revisar containers", "contingencia".
version: 1.1.0
---

# Review a slow cluster

The plan, with every endpoint and command, is `docs/context/slow-cluster-review.adoc`. Read it first;
this is the order to walk it in and what each step decides. Container Insights is off: the JVM
services record their own `container_*` metrics in OpenObserve; the backoffice reads rqlite's
(`rqlite_*`) and Redis's (`redis_*`) every minute into OpenObserve too; everything has CPU and memory
per service in `AWS/ECS`.

Everything here reads. Run AWS commands from `devenv shell` with `AWS_ENDPOINT_URL` unset; reach
rqlite and OpenObserve from the tailnet. Do not restart, scale or redeploy anything as part of the
review: report what you found and let the user decide.

## Steps

1. **Scope.** `https://<domain>/<slug>/api/health` for the slow location and a healthy one, then the
   target groups' health and `TargetResponseTime` in `AWS/ApplicationELB`. All slow → something
   shared (rqlite, Redis, capacity). One → that location's task or its controller.
2. **ECS.** `describe-services` (running against desired, deployments, events) and the stopped tasks'
   `stoppedReason`. An OOM kill, failing health checks or a deployment in progress usually ends the
   review here.
3. **CPU and memory.** `container_cpu_usage` and `container_memory_usage` in OpenObserve for the API
   (a location's task is 0.25 vCPU, 512 MiB), the backoffice and the relay; `AWS/ECS`
   `CPUUtilization` and `MemoryUtilization` for rqlite, Redis and OpenObserve.
4. **rqlite.** In OpenObserve, `rqlite_node_leader` and `rqlite_node_reachable` per node, and
   `rqlite_raft_applied_index` falling behind `rqlite_raft_commit_index`. Live, find the three nodes'
   private addresses (`ecs describe-tasks`), then `/nodes?ver=2`, `/status`, `/readyz` and
   `/debug/vars` on each. No leader, or one node unreachable, slows every write. In traces, time in
   `<OPERATION> <table>` spans is rqlite; time in `transaction` is the commit.
5. **One slow request.** In OpenObserve, open a slow `<UseCase> @ <slug>` trace and find the child
   holding the time: `command`, `transaction`, `events <Handler>`, or `UniFi <action>` (the venue's
   controller through Tailscale).
6. **Locks.** Redis's `redis_*` metrics in OpenObserve (CPU time, memory, network, commands, the
   locks held as `redis_db_keys`); their line stopping is the backoffice no longer reaching it.
   Redis down shows as tasks stuck in their migrations at start ("The migration lock's
   Redis instances did not answer; trying again" in their logs) and the backoffice refusing
   operations with `LockUnavailable` ("Not enough of the lock's Redis instances answered in time…");
   a held `captal:access-points` refuses access point changes with `AccessPointsBusy` until the change
   holding it ends, or its 30 seconds pass if that change's process died.
7. **Change feed.** The `<prefix>-*` queues' depth and the two dead letters
   (`<prefix>-locations-dead-letter`, `<prefix>-mcp-dead-letter`).
8. **Logs.** `aws logs tail /ecs/<service> --since 15m`, filtered on `ERROR` and `WARN`.

## Report

Say which step found the cause, with the numbers or lines that show it, and what the plan cannot see
for that service (the plan's last section). If nothing explains it, say which steps came back clean.
