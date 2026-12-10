## GET http://localhost:39403/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Thu, 10 Dec 2026 01:50:26 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:39403/health' \
  -H 'Authorization: Bearer test-token'
```
