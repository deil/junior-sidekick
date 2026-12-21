# Sidekick Example App

Start Docker and make sure `docker compose` is available. Use the `SidekickBotApp` IntelliJ run configuration or run `mise run dev` from the repository root. Both use the Spring `local` profile.

To launch directly with Gradle:

```shell
./gradlew :example-app:bootRun
```

These launches start the local observability stack. Grafana is available at <http://localhost:3000> by default and keeps running when Sidekick stops.

To stop the stack, run `docker compose -f observability/docker-compose.yaml stop` from the repository root.
