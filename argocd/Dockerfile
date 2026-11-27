FROM ubuntu:26.4

RUN apt update && apt install -y curl ca-certificates 

RUN curl -sSL -o argocd-linux-amd64 https://github.com/argoproj/argo-cd/releases/latest/download/argocd-linux-amd64
RUN install -m 555 argocd-linux-amd64 /usr/local/bin/argocd && argocd-linux-amd64

