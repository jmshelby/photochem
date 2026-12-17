# The app on a laptop; see compose.yml. Deployed stages run on Lambda instead.
FROM clojure:temurin-21-tools-deps
RUN apt-get update && apt-get install -y --no-install-recommends curl && rm -rf /var/lib/apt/lists/*
# the same user id as the emulator, whose credentials only their owner can read
RUN useradd --uid 1000 --create-home app && install -d -o app /app
USER app
WORKDIR /app
COPY deps.edn ./
RUN clojure -P -M:run
COPY resources resources
COPY src src
EXPOSE 8080
HEALTHCHECK --interval=1s --timeout=5s --retries=60 CMD curl -sf http://127.0.0.1:8080/health
ENTRYPOINT ["clojure", "-M:run"]
