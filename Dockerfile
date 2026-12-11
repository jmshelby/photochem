# ---- UI build ----
FROM node:22-bookworm-slim AS ui
RUN apt-get update && apt-get install -y --no-install-recommends openjdk-17-jre-headless && rm -rf /var/lib/apt/lists/*
WORKDIR /ui
COPY ui/package.json ui/package-lock.json* ./
RUN mkdir -p /resources/public/assets && (npm ci || npm install)
COPY ui/ ./
RUN npx shadow-cljs release app

# ---- backend build ----
FROM clojure:temurin-21-tools-deps-bookworm-slim AS build
WORKDIR /app
COPY deps.edn build.clj ./
RUN clojure -P && clojure -P -T:build
COPY src src
COPY resources resources
COPY --from=ui /resources/public/assets/js resources/public/assets/js
COPY --from=ui /resources/public/assets/leaflet resources/public/assets/leaflet
RUN clojure -T:build uber

# ---- runtime ----
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /app/target/photochem.jar /app/photochem.jar
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70"
ENTRYPOINT ["sh", "-c", "exec java $JAVA_OPTS -jar /app/photochem.jar \"$@\"", "--"]
