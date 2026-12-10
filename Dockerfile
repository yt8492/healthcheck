FROM eclipse-temurin:25-jdk AS build
WORKDIR /build
COPY gradlew gradle.properties settings.gradle.kts build.gradle.kts ./
COPY gradle/ gradle/
COPY frontend/build.gradle.kts frontend/
COPY androidApp/build.gradle.kts androidApp/
COPY shared/ shared/
COPY backend/build.gradle.kts backend/
COPY backend/api/build.gradle.kts backend/api/
COPY backend/sync/build.gradle.kts backend/sync/
COPY backend/storage/ backend/storage/

FROM build AS build-sync
COPY backend/sync/src/ backend/sync/src/
RUN ./gradlew --no-daemon :backend:sync:installDist

FROM build AS build-api
COPY backend/api/src/ backend/api/src/
COPY docs/openapi.json docs/
RUN ./gradlew --no-daemon :backend:api:installDist

FROM eclipse-temurin:25-jre AS runtime
WORKDIR /app
ENV JAVA_OPTS="-XX:MaxRAMPercentage=50.0"
USER 10001:10001

FROM runtime AS sync
COPY --from=build-sync /build/backend/sync/build/install/sync/ /app/
ENTRYPOINT ["/app/bin/sync"]
CMD ["sync"]

FROM runtime AS api
ENV HOST=0.0.0.0 PORT=8080
COPY --from=build-api /build/backend/api/build/install/api/ /app/
EXPOSE 8080
CMD ["/app/bin/api"]
