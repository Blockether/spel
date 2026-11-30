## GET http://localhost:34487/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Mon, 30 Nov 2026 10:36:12 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:34487/health' \
  -H 'Authorization: Bearer test-token'
```
