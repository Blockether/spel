## GET http://localhost:42979/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Tue, 08 Dec 2026 12:09:00 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:42979/health' \
  -H 'Authorization: Bearer test-token'
```
