## GET http://localhost:34391/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Tue, 01 Dec 2026 16:43:49 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:34391/health' \
  -H 'Authorization: Bearer test-token'
```
