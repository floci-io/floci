FROM docker.io/library/alpine:3.21
RUN apk add --no-cache zstd
CMD ["sleep", "2147483647"]
