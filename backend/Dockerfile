# PeopleMind AI backend — multi-stage build (Java 21, Spring Boot 4.2).
FROM eclipse-temurin:21.0.13.1_2-jdk-noble AS build
COPY --from=certs . /usr/local/share/ca-certificates/extra/
# Trust extra corporate/proxy CAs if present (directory may be empty on normal machines).
RUN set -e; update-ca-certificates >/dev/null; for c in /usr/local/share/ca-certificates/extra/*.crt; do \
      [ -f "$c" ] || continue; \
      keytool -importcert -noprompt -cacerts -storepass changeit -alias "$(basename "$c")" -file "$c" >/dev/null; \
    done
WORKDIR /src
COPY .mvn/ .mvn/
# Set permissions explicitly for build contexts created on Windows as well as Linux.
COPY --chmod=0755 mvnw ./
COPY pom.xml ./
COPY src/ src/
RUN --mount=type=cache,target=/root/.m2 ./mvnw -q -B -DskipTests package \
 && java -Djarmode=tools -jar target/peoplemind-backend.jar extract --layers --launcher --destination /layers

FROM eclipse-temurin:21.0.13.1_2-jre-noble
RUN groupadd --system app && useradd --system --gid app --home-dir /app app \
 && mkdir -p /app /var/lib/peoplemind/documents && chown -R app:app /app /var/lib/peoplemind
WORKDIR /app
COPY --from=build /layers/dependencies/ ./
COPY --from=build /layers/spring-boot-loader/ ./
COPY --from=build /layers/snapshot-dependencies/ ./
COPY --from=build /layers/application/ ./
USER app
EXPOSE 8080
ENV JAVA_TOOL_OPTIONS="-XX:MaxRAMPercentage=70 -XX:+ExitOnOutOfMemoryError -Dfile.encoding=UTF-8"
HEALTHCHECK --interval=10s --timeout=5s --start-period=60s --retries=30 \
  CMD wget -q -O /dev/null http://127.0.0.1:8080/actuator/health/readiness || exit 1
ENTRYPOINT ["java", "org.springframework.boot.loader.launch.JarLauncher"]
