## GET http://localhost:42649/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Thu, 03 Dec 2026 15:52:31 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:42649/health' \
  -H 'Authorization: Bearer test-token'
```
