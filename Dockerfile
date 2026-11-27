FROM maven:3.9-eclipse-temurin-21 AS backend
WORKDIR /build
COPY pom.xml maven-mirror.xml Parish.java Passkeys.java ./
RUN mvn -B -s maven-mirror.xml -DskipTests package || mvn -B -DskipTests package

FROM mcr.microsoft.com/dotnet/sdk:10.0 AS frontend
WORKDIR /build
COPY ParishFrontend.csproj Frontend.cs *.razor styles.css browser-auth.js ./
RUN dotnet publish ParishFrontend.csproj -c Release -o /app

FROM eclipse-temurin:21-jre-noble AS jre
FROM mcr.microsoft.com/dotnet/aspnet:10.0
WORKDIR /app
COPY --from=jre /opt/java/openjdk /opt/java/openjdk
COPY --from=backend /build/target/parish-backend-1.0.jar ./parish-backend.jar
COPY --from=frontend /app/ ./
COPY schema.sql start-parish.sh ./
RUN sed -i 's/\r$//' start-parish.sh
ENV PARISH_API_PORT=4311
USER $APP_UID
CMD ["bash","/app/start-parish.sh"]
