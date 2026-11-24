# Etapa 1: compilar con Gradle
FROM eclipse-temurin:21-jdk AS compilacion
WORKDIR /app
COPY gradlew settings.gradle.kts build.gradle.kts ./
COPY gradle ./gradle
RUN chmod +x gradlew && ./gradlew --no-daemon dependencies > /dev/null
COPY src ./src
RUN ./gradlew --no-daemon installDist -x test

# Etapa 2: imagen ligera para ejecutar
FROM eclipse-temurin:21-jre
WORKDIR /app
COPY --from=compilacion /app/build/install/sidii-backend ./
ENV PORT=8080
EXPOSE 8080
CMD ["./bin/sidii-backend"]
