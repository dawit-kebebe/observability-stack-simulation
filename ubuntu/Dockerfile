FROM ubuntu:26.04

RUN apt update && apt install curl ca-certificates -y
RUN curl -LO "https://dl.k8s.io/release/$(curl -L -s https://dl.k8s.io/release/stable.txt)/bin/linux/amd64/kubectl" && install -o root -g root -m 0755 kubectl /usr/local/bin/kubectl
# RUN curl -fsSL -o /usr/bin/zot https://github.com/project-zot/zot/releases/download/v2.1.0/zot-linux-amd64 && chmod +x /usr/bin/zot

# ARG ZOT_USERNAME=myUserName
# ARG ZOT_PASSWORD=myPassword

# COPY ./.zotconfig/config.json /etc/zot/
# RUN htpasswd -bnB ${ZOT_USERNAME} ${ZOT_PASSWORD} > /etc/zot/htpasswd

# COPY ./setup_zot.sh /
# RUN bash setup_zot.sh

COPY ./setup_k3s_config.sh /

# CMD ["sh", "-c", "chmod +x setup_k3s_config.sh && ./setup_k3s_config.sh && exec /bin/bash"]

CMD ["sh", "-c", "bash ./setup_k3s_config.sh && exec sleep infinity"]