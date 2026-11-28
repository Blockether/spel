## GET http://localhost:43351/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Sat, 28 Nov 2026 19:07:35 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:43351/health' \
  -H 'Authorization: Bearer test-token'
```
