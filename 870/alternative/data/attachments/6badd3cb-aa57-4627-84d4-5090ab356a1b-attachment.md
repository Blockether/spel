## PATCH http://localhost:45377/echo → 200 OK

### Request Body
```json
{
  "email": "eve@new.com"
}
```

### Response Headers
```
content-length: 64
content-type: application/json
date: Sun, 29 Nov 2026 18:59:48 GMT
```

### Response Body
```json
{
  "method": "PATCH",
  "path": "/echo",
  "body": {
    "email": "eve@new.com"
  }
}
```

### cURL
```bash
curl 'http://localhost:45377/echo' \
  -X PATCH \
  -d '{
  "email": "eve@new.com"
}'
```
