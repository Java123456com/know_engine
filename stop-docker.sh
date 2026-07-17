#!/bin/bash

# ============================================================
# KnowEngine 中间件停止脚本
# 使用方法: bash stop-docker.sh
# ============================================================

echo "=========================================="
echo "  KnowEngine Docker 中间件停止脚本"
echo "=========================================="

echo ""
echo "停止所有服务..."

echo "[1/6] 停止 XXL-Job Admin..."
docker stop know-engine-xxl-job-admin
docker rm know-engine-xxl-job-admin

echo "[2/6] 停止 MinIO..."
docker stop know-engine-minio
docker rm know-engine-minio

echo "[3/6] 停止 Neo4j..."
docker stop know-engine-neo4j
docker rm know-engine-neo4j

echo "[4/6] 停止 Elasticsearch..."
docker stop know-engine-elasticsearch
docker rm know-engine-elasticsearch

echo "[5/6] 停止 Redis..."
docker stop know-engine-redis
docker rm know-engine-redis

echo "[6/6] 停止 MySQL..."
docker stop know-engine-mysql
docker rm know-engine-mysql

echo ""
echo "=========================================="
echo "  所有服务已停止!"
echo "=========================================="
echo ""
echo "查看容器状态: docker ps"
echo "如需删除数据: rm -rf /opt/know-engine/data"
echo ""
