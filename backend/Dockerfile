# One image for the whole web app: the Kotlin backend serves the built Vue
# frontend itself, exactly as the AWS Lambda deployment does. Build from the
# repository root:  docker build -f backend/Dockerfile .

# --- frontend ---------------------------------------------------------------
FROM node:22-alpine AS frontend-build
WORKDIR /app

# Dependencies are installed from the lockfile first so this layer is reused
# whenever only source files change.
COPY frontend/package.json frontend/package-lock.json ./
RUN npm ci

COPY frontend/ ./
RUN npm run build

# --- backend ----------------------------------------------------------------
FROM gradle:8.14.3-jdk21 AS backend-build
WORKDIR /home/gradle/src

COPY backend/build.gradle.kts backend/settings.gradle.kts ./
COPY backend/src ./src

# The Gradle cache lives in a BuildKit cache mount rather than an image layer:
# Gradle 8 renames directories inside its transforms cache, which fails on
# overlayfs when those directories were created in an earlier layer
# ("Could not move inconsistent immutable workspace"). The mount still keeps
# downloaded dependencies between builds.
RUN --mount=type=cache,target=/home/gradle/.gradle \
    gradle bootJar --no-daemon -x test \
    # Unpacked jar layout: starts faster than the nested fat jar, which matters
    # for Lambda cold starts.
    && java -Djarmode=tools -jar build/libs/*.jar extract --destination /app

# --- AWS Lambda package (deploy/aws/deploy.sh copies /package out) ------------
FROM scratch AS lambda-package
COPY --from=backend-build /app /package/app
COPY --from=frontend-build /app/dist /package/static

# --- local runtime ------------------------------------------------------------
FROM eclipse-temurin:21-jre-alpine AS runtime
WORKDIR /app

# The vision pipeline decodes JPEGs through ImageIO, which needs fontconfig and
# the headless AWT libraries that the slim base image leaves out.
RUN apk add --no-cache fontconfig freetype ttf-dejavu curl \
    && addgroup -S app && adduser -S -G app app

COPY --from=backend-build /app /app/backend
COPY --from=frontend-build /app/dist /app/static
USER app

EXPOSE 8080
ENV STATIC_DIR=/app/static \
    JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=75 -Djava.awt.headless=true"

HEALTHCHECK --interval=15s --timeout=5s --start-period=60s --retries=5 \
    CMD curl -fsS http://localhost:8080/actuator/health || exit 1

ENTRYPOINT ["java", "-jar", "/app/backend/app.jar"]
