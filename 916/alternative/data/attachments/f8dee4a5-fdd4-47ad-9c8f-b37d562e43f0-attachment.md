## GET http://localhost:44555/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Thu, 17 Dec 2026 15:49:02 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:44555/health' \
  -H 'Authorization: Bearer test-token'
```
