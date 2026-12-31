# EKS Auto Mode block storage: the upstream aws-ebs-csi-driver, compiled with a plugin that registers it as
# ebs.csi.eks.amazonaws.com, on the driver's own runtime image, with the CSI sidecars it runs beside.
FROM docker.io/library/golang:1.27.5 AS builder
WORKDIR /src
# Docker's classic builder, which Floci builds with, takes no ADD --checksum: the download is checked here instead.
RUN curl -fsSL -o /src.tar.gz \
        https://github.com/kubernetes-sigs/aws-ebs-csi-driver/archive/refs/tags/v1.70.0.tar.gz \
    && echo '1a389caca0b9c412da553e8cdc2ef18c322908fe37347a0f56369bd7dafd4f71  /src.tar.gz' | sha256sum -c - \
    && tar -xzf /src.tar.gz --strip-components=1 && rm /src.tar.gz
COPY eks-auto-mode-ebs-csi-plugin.go pkg/plugin/plugin.go
RUN PKG=github.com/kubernetes-sigs/aws-ebs-csi-driver; CGO_ENABLED=0 go build -mod=readonly \
    -ldflags "-X ${PKG}/pkg/driver.driverVersion=v1.70.0 -X ${PKG}/pkg/cloud.driverVersion=v1.70.0 -s -w" \
    -o /aws-ebs-csi-driver ./cmd/

FROM public.ecr.aws/csi-components/csi-provisioner:v6.4.1-eksbuild.1 AS provisioner
FROM public.ecr.aws/csi-components/csi-attacher:v4.13.1-eksbuild.1 AS attacher
FROM public.ecr.aws/csi-components/csi-resizer:v2.3.1-eksbuild.1 AS resizer
FROM public.ecr.aws/csi-components/csi-node-driver-registrar:v2.18.1-eksbuild.1 AS registrar

FROM public.ecr.aws/ebs-csi-driver/aws-ebs-csi-driver:v1.70.0
COPY --from=builder /aws-ebs-csi-driver /bin/aws-ebs-csi-driver
COPY --from=provisioner /csi-provisioner /bin/csi-provisioner
COPY --from=attacher /csi-attacher /bin/csi-attacher
COPY --from=resizer /csi-resizer /bin/csi-resizer
COPY --from=registrar /csi-node-driver-registrar /bin/csi-node-driver-registrar
