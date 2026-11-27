FROM ubuntu:26.04

ENV DEBIAN_FRONTEND=noninteractive
RUN apt clean && apt update && apt install --no-install-recommends ca-certificates curl apache2-utils -y && rm -rf /var/lib/apt/lists/*
RUN curl -fsSL -o /usr/bin/zot https://github.com/project-zot/zot/releases/download/v2.1.0/zot-linux-amd64

ARG ZOT_USERNAME=myUserName
ARG ZOT_PASSWORD=myPassword

COPY ./config.json /etc/zot/
RUN htpasswd -bnB ${ZOT_USERNAME} ${ZOT_PASSWORD} > /etc/zot/htpasswd

COPY ./setup_zot.sh /
RUN chmod +x setup_zot.sh && sh setup_zot.sh

CMD ["sh", "-c", "zot serve /etc/zot/config.json" ]