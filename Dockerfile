FROM eclipse-temurin:25-jdk AS build
WORKDIR /build
COPY gradlew gradle.properties settings.gradle.kts build.gradle.kts ./
COPY gradle/ gradle/
COPY frontend/build.gradle.kts frontend/
COPY androidApp/build.gradle.kts androidApp/
COPY shared/ shared/
COPY backend/ backend/
COPY docs/openapi.json docs/
RUN ./gradlew --no-daemon :backend:installDist

FROM eclipse-temurin:25-jre
WORKDIR /app
ENV HOST=0.0.0.0 PORT=8080 JAVA_OPTS="-XX:MaxRAMPercentage=50.0"
COPY --from=build /build/backend/build/install/backend/ /app/
USER 10001:10001
EXPOSE 8080
CMD ["/app/bin/backend"]
