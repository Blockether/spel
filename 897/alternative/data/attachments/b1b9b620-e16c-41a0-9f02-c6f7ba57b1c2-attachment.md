## POST http://localhost:39009/echo → 200 OK

### Request Body
```json
{
  "name": "Eve",
  "action": "create"
}
```

### Response Headers
```
content-length: 72
content-type: application/json
date: Thu, 10 Dec 2026 11:09:05 GMT
```

### Response Body
```json
{
  "method": "POST",
  "path": "/echo",
  "body": {
    "name": "Eve",
    "action": "create"
  }
}
```

### cURL
```bash
curl 'http://localhost:39009/echo' \
  -X POST \
  -d '{
  "name": "Eve",
  "action": "create"
}'
```
