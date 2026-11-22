# Copyright (c) Ice Tea Group LLC.
# Licensed under the MIT License. See LICENSE in the project root for license information.

# The standalone ASP.NET Core DbProxy server with the four database drivers.
# Build from the repository root:  docker build -f server/aspnet/Dockerfile -t dbproxy-aspnet .
# Run: configuration through environment variables (DbProxy__Targets__sales__Provider=sqlserver, …) or a mounted
# /app/appsettings.Production.json; see docs/SERVER-ASPNET.md ("Docker").
# The framework-dependent output is the same on every platform: build once on the build machine's own platform.
FROM --platform=$BUILDPLATFORM mcr.microsoft.com/dotnet/sdk:10.0 AS build
WORKDIR /src
COPY Directory.Build.props Directory.Packages.props ./
COPY assets/ assets/
COPY client/dotnet/src/DbProxy.Client/Protocol/ client/dotnet/src/DbProxy.Client/Protocol/
COPY server/aspnet/src/ server/aspnet/src/
RUN dotnet publish server/aspnet/src/DbProxy.Server.Host -c Release -o /app -p:UseAppHost=false -p:EnableSourceLink=false

FROM mcr.microsoft.com/dotnet/aspnet:10.0
WORKDIR /app
COPY --from=build /app .
COPY LICENSE THIRD-PARTY-NOTICES.md /app/
ENV ASPNETCORE_HTTP_PORTS=8080
EXPOSE 8080
USER $APP_UID
ENTRYPOINT ["dotnet", "DbProxy.Server.Host.dll"]
