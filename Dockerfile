# Run SK Video Downloader on any server / cloud (then open it from any phone or computer)
FROM python:3.12-slim
RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg && rm -rf /var/lib/apt/lists/*
WORKDIR /app
COPY requirements.txt .
RUN pip install --no-cache-dir -r requirements.txt
COPY . .
RUN useradd -m app && mkdir -p /data /downloads && chown app /data /downloads
USER app
ENV HOST=0.0.0.0 PORT=5000 DATA_DIR=/data DOWNLOAD_DIR=/downloads
EXPOSE 5000
CMD ["python", "app.py"]
