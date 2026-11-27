# ---- build stage ----
FROM maven:3.9-eclipse-temurin-21 AS build
WORKDIR /build
COPY pom.xml lombok.config ./
RUN mvn -q -B dependency:go-offline
COPY src ./src
RUN mvn -q -B package -DskipTests

# ---- runtime stage ----
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=build /build/target/smartparking-system-0.0.1-SNAPSHOT.jar app.jar
EXPOSE 9191
ENV JAVA_TOOL_OPTIONS="-Duser.timezone=Asia/Kolkata"
ENTRYPOINT ["java", "-jar", "app.jar"]
