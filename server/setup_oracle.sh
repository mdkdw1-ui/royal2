#!/usr/bin/env bash
set -e

sudo apt-get update -y
sudo apt-get install -y python3-venv python3-pip curl iptables

cd /opt/royal2
python3 -m venv venv
./venv/bin/pip install --upgrade pip
./venv/bin/pip install -r requirements.txt

# 2GB swap (필요 시)
if ! sudo swapon --show | grep -q '/swapfile'; then
  sudo fallocate -l 2G /swapfile || true
  sudo chmod 600 /swapfile || true
  sudo mkswap /swapfile || true
  sudo swapon /swapfile || true
  echo '/swapfile none swap sw 0 0' | sudo tee -a /etc/fstab
fi

sudo tee /etc/systemd/system/royal2.service >/dev/null <<'UNIT'
[Unit]
Description=Royal2 FastAPI Solver
After=network.target

[Service]
WorkingDirectory=/opt/royal2
ExecStart=/opt/royal2/venv/bin/uvicorn app:app --host 0.0.0.0 --port 40001
Restart=always
RestartSec=3
User=ubuntu
Environment=PYTHONUNBUFFERED=1

[Install]
WantedBy=multi-user.target
UNIT

sudo systemctl daemon-reload
sudo systemctl enable --now royal2
sudo systemctl restart royal2

# OCI Ubuntu 방화벽
sudo iptables -I INPUT 6 -m state --state NEW -p tcp --dport 40001 -j ACCEPT || true
sudo netfilter-persistent save || true

systemctl --no-pager --full status royal2
curl -s http://127.0.0.1:40001/health
