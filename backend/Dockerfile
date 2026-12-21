FROM eclipse-temurin:25-jdk-alpine AS build
WORKDIR /app
COPY gradle/ gradle/
COPY gradlew build.gradle* settings.gradle* ./
# Maven Central rate-limits shared build hosts (429). Each attempt keeps what it
# already downloaded, so a retry only fetches what is still missing.
RUN for attempt in 1 2 3; do \
        ./gradlew dependencies --no-daemon && exit 0; \
        echo "Dependency download failed (attempt $attempt); retrying"; sleep $((attempt * 30)); \
    done; exit 1
COPY src/ src/
RUN ./gradlew bootJar --no-daemon

FROM eclipse-temurin:25-jre-alpine
WORKDIR /app
COPY --from=build /app/build/libs/*.jar app.jar
EXPOSE 8080
ENTRYPOINT ["java", "-jar", "app.jar"]
