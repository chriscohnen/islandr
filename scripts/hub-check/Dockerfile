FROM ubuntu:24.04 AS hub
RUN apt-get update -qq \
 && DEBIAN_FRONTEND=noninteractive apt-get install -y -qq --no-install-recommends \
      sudo wireguard-tools nftables iproute2 iputils-ping python3 openssh-server openssh-client ca-certificates curl >/dev/null \
 && useradd --system --home-dir /var/lib/islandr islandr
COPY hub_check.py /hub_check.py
CMD ["python3", "-u", "/hub_check.py"]

# With a bucket to back up to: an S3 server that checks signatures and policies.
FROM hub AS restore
COPY --from=versity/versitygw:v1.12.0 /usr/local/bin/versitygw /usr/local/bin/versitygw
COPY restore_check.py /restore_check.py
CMD ["python3", "-u", "/restore_check.py"]
