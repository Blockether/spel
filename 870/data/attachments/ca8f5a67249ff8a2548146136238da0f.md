## GET http://localhost:33615/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Sun, 29 Nov 2026 18:59:45 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:33615/health' \
  -H 'Authorization: Bearer test-token'
```
