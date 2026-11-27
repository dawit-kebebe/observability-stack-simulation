addgroup --system zot && adduser --system --ingroup zot --no-create-home --disabled-login --shell /usr/sbin/nologin zot
mkdir -p /data/zot /var/log/zot
chown -R zot:zot /data/zot /var/log/zot
chown -R root:root /etc/zot/
chmod +x /usr/bin/zot
zot verify /etc/zot/config.json