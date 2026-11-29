## GET http://localhost:34345/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Sun, 29 Nov 2026 14:40:29 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:34345/health' \
  -H 'Authorization: Bearer test-token'
```
