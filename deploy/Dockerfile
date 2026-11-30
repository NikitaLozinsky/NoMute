FROM eclipse-temurin:21-jre-jammy
RUN apt-get update && apt-get install -y --no-install-recommends curl ca-certificates \
    && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY server.jar /app/server.jar
COPY static/ /app/static/
ENV NOMUTE_STATIC_DIR=/app/static NOMUTE_JAVA_DATA_DIR=/data \
    NOMUTE_MUSIC_ROOT=/music JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70"
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "/app/server.jar"]
