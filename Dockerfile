FROM maven:3.9.6-eclipse-temurin-17 AS build
WORKDIR /app

COPY pom.xml ./
COPY src ./src

RUN mvn -q -DskipTests package

FROM eclipse-temurin:17-jre
WORKDIR /app

RUN apt-get update \
    && apt-get install -y --no-install-recommends ffmpeg curl unzip \
    && rm -rf /var/lib/apt/lists/*

RUN mkdir -p /opt/vosk \
    && curl -L https://alphacephei.com/vosk/models/vosk-model-small-ru-0.22.zip -o /tmp/vosk-model.zip \
    && unzip /tmp/vosk-model.zip -d /opt/vosk \
    && rm /tmp/vosk-model.zip

ENV VOSK_MODEL_PATH=/opt/vosk/vosk-model-small-ru-0.22

COPY --from=build /app/target/famili-droch-bot-1.0-SNAPSHOT.jar /app/app.jar

CMD ["java", "-jar", "/app/app.jar"]
