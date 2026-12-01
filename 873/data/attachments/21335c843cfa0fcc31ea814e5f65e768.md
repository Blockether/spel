## PATCH http://localhost:42413/echo → 200 OK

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
date: Tue, 01 Dec 2026 14:02:39 GMT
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
curl 'http://localhost:42413/echo' \
  -X PATCH \
  -d '{
  "email": "eve@new.com"
}'
```
