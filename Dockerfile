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
# Memoria ajustada al plan gratuito de Render (512 MB)
ENV JAVA_OPTS="-XX:MaxRAMPercentage=70 -XX:+UseSerialGC -Xss512k"
EXPOSE 8080
CMD ["./bin/sidii-backend"]
