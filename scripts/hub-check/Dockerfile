FROM ubuntu:24.04
RUN apt-get update -qq \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      sudo wireguard-tools nftables iproute2 iputils-ping python3 openssh-server openssh-client ca-certificates >/dev/null \
 && useradd --system --home-dir /var/lib/islandr islandr
COPY hub_check.py /hub_check.py
CMD ["python3", "-u", "/hub_check.py"]
