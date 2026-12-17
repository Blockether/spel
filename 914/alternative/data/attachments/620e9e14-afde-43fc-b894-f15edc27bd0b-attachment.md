## PATCH http://localhost:39087/echo → 200 OK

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
date: Thu, 17 Dec 2026 08:01:06 GMT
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
curl 'http://localhost:39087/echo' \
  -X PATCH \
  -d '{
  "email": "eve@new.com"
}'
```
