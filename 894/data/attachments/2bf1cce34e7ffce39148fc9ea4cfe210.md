## GET http://localhost:43395/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Thu, 10 Dec 2026 00:50:47 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:43395/health' \
  -H 'Authorization: Bearer test-token'
```
