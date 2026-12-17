## GET http://localhost:43131/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Thu, 17 Dec 2026 08:01:03 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:43131/health' \
  -H 'Authorization: Bearer test-token'
```
