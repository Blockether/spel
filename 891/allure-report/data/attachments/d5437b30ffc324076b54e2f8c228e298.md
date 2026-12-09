## GET http://localhost:37717/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Wed, 09 Dec 2026 22:17:57 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:37717/health' \
  -H 'Authorization: Bearer test-token'
```
