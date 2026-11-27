#!/bin/bash
set -e

echo "=== Inicializando recursos AWS en LocalStack (S3 + SQS + DLQ) ==="

# 1. Crear Buckets S3
awslocal s3 mb s3://reading-wrapped-imports || true
awslocal s3 mb s3://reading-wrapped-assets || true

# Configurar CORS en ambos buckets para subida directa desde navegador (PUT Presigned URL)
cat << 'EOF' > /tmp/cors.json
{
  "CORSRules": [
    {
      "AllowedHeaders": ["*"],
      "AllowedMethods": ["GET", "PUT", "POST", "HEAD"],
      "AllowedOrigins": ["*"],
      "ExposeHeaders": ["ETag"],
      "MaxAgeSeconds": 3000
    }
  ]
}
EOF

awslocal s3api put-bucket-cors --bucket reading-wrapped-imports --cors-configuration file:///tmp/cors.json
awslocal s3api put-bucket-cors --bucket reading-wrapped-assets --cors-configuration file:///tmp/cors.json

# 2. Crear Dead Letter Queue (DLQ)
awslocal sqs create-queue --queue-name reading-imports-dlq
DLQ_ARN=$(awslocal sqs get-queue-attributes \
  --queue-url http://localhost:4566/000000000000/reading-imports-dlq \
  --attribute-names QueueArn \
  --query 'Attributes.QueueArn' \
  --output text)

# 3. Crear Cola Principal con RedrivePolicy hacia DLQ (maxReceiveCount = 3)
# Usamos VisibilityTimeout=3 en local para que los 3 reintentos del test de DLQ completen rapidamente
cat << EOF > /tmp/queue-attributes.json
{
  "VisibilityTimeout": "3",
  "RedrivePolicy": "{\"deadLetterTargetArn\":\"${DLQ_ARN}\",\"maxReceiveCount\":\"3\"}"
}
EOF

awslocal sqs create-queue \
  --queue-name reading-imports-queue \
  --attributes file:///tmp/queue-attributes.json

MAIN_QUEUE_ARN=$(awslocal sqs get-queue-attributes \
  --queue-url http://localhost:4566/000000000000/reading-imports-queue \
  --attribute-names QueueArn \
  --query 'Attributes.QueueArn' \
  --output text)

# 4. Configurar Notificacion S3 (s3:ObjectCreated:*) -> SQS (reading-imports-queue)
cat << EOF > /tmp/s3-notification.json
{
  "QueueConfigurations": [
    {
      "Id": "S3ToSqsReadingImports",
      "QueueArn": "${MAIN_QUEUE_ARN}",
      "Events": ["s3:ObjectCreated:*"],
      "Filter": {
        "Key": {
          "FilterRules": [
            {
              "Name": "prefix",
              "Value": "uploads/"
            }
          ]
        }
      }
    }
  ]
}
EOF

awslocal s3api put-bucket-notification-configuration \
  --bucket reading-wrapped-imports \
  --notification-configuration file:///tmp/s3-notification.json

echo "=== Recursos LocalStack listos ==="
