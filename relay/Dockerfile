# Relay del acceso remoto de WrtControl. Ver relay/README.md.
FROM golang:1.27.3-alpine AS build
WORKDIR /src
COPY go.mod go.sum ./
RUN go mod download
COPY . .
RUN CGO_ENABLED=0 go build -trimpath -ldflags="-s -w -buildid=" -o /out/wrtc-relay ./cmd/wrtc-relay \
    && mkdir -p /out/data

FROM gcr.io/distroless/static-debian12:nonroot
COPY --from=build /out/wrtc-relay /usr/local/bin/wrtc-relay
# El volumen hereda el dueño de esta carpeta la primera vez: el usuario sin privilegios (65532).
COPY --from=build --chown=65532:65532 /out/data /data
USER nonroot
VOLUME /data
ENTRYPOINT ["wrtc-relay"]
CMD ["serve"]
