# pi-agent-java (vendored subset)

Source: https://github.com/intent-as-a-service/pi-agent-java
Commit: 48634ca0c134 (main, 2026-09-14)
License: MIT (see LICENSE in this directory)

Vendored packages (copied into `src/main/java/dev/pi/`):
- `dev.pi.ai`      <- `pi-ai/src/main/java/dev/pi/ai`
- `dev.pi.agent`   <- `pi-agent/src/main/java/dev/pi/agent`
- `dev.pi.telemetry` <- `pi-telemetry/src/main/java/dev/pi/telemetry`

Only third-party runtime dependency: `com.fasterxml.jackson.core:jackson-databind`
(provided by Spring Boot). Local patches should be minimal and documented here.

## Local patches
- `dev.pi.ai.api.OpenAiCompletions.buildParams`: when the model provider is `siliconflow`
  (or its baseUrl contains `siliconflow`), sends `enable_thinking` = `true` when reasoning is
  active and `false` otherwise (SiliconFlow / Qwen3 thinking switch, matching `SiliconFlowClient`).
