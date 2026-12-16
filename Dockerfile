 # Stage 1: Build frontend
FROM node:22-alpine AS frontend-builder
WORKDIR /build/frontend
RUN npm install -g pnpm@9.14.4
COPY frontend/package.json frontend/pnpm-lock.yaml ./
RUN pnpm install --frozen-lockfile
COPY frontend/ ./
RUN pnpm build

# Stage 2: Build backend
FROM maven:3.9.6-eclipse-temurin-17 AS backend-builder
WORKDIR /build
COPY pom.xml .
RUN mvn dependency:go-offline -B
COPY src ./src
# Copy frontend dist into Spring Boot static resources
COPY --from=frontend-builder /build/frontend/dist/ src/main/resources/static/
RUN mvn clean package -DskipTests -B

# Stage 3: Runtime
FROM eclipse-temurin:17-jre
WORKDIR /app

RUN groupadd -r ragsprout && useradd -r -g ragsprout ragsprout

RUN mkdir -p /app/logs /app/data/documents && chown -R ragsprout:ragsprout /app

COPY --from=backend-builder /build/target/*.jar app.jar

USER ragsprout

EXPOSE 8080

HEALTHCHECK --interval=30s --timeout=10s --start-period=60s --retries=3 \
    CMD wget -qO- http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-XX:+UseContainerSupport", "-XX:MaxRAMPercentage=75.0", "-Dfile.encoding=UTF-8", "-Dsun.jnu.encoding=UTF-8", "-jar", "app.jar"]
