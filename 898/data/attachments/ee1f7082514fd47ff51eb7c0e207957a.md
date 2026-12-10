## GET http://localhost:36737/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Thu, 10 Dec 2026 12:09:36 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:36737/health' \
  -H 'Authorization: Bearer test-token'
```
