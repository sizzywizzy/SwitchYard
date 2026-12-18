# Two stages: a full JDK to build the jar, then a JRE-only image to run it.
# The build tools never reach the final image, which keeps it small and gives
# an attacker less to work with.

# ---- build ----
FROM eclipse-temurin:21-jdk AS build
WORKDIR /src

# Copy the build definition first and download dependencies in their own layer.
# Docker caches layers by their inputs: as long as pom.xml is unchanged, a code
# change reuses this layer and the build skips straight to compiling.
COPY mvnw pom.xml ./
COPY .mvn .mvn
RUN sh ./mvnw -B --no-transfer-progress dependency:go-offline

COPY src src
# Tests ran in CI and locally; the image build only packages.
RUN sh ./mvnw -B --no-transfer-progress -DskipTests package

# ---- run ----
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /src/target/switchyard-0.1.0-SNAPSHOT.jar switchyard.jar

# One image, two roles. The default command runs the balancer; the backend
# services in docker-compose.yml override it to run the test backend class.
EXPOSE 8080 8081
ENTRYPOINT ["java"]
CMD ["-jar", "switchyard.jar", "/config/switchyard.yaml"]
