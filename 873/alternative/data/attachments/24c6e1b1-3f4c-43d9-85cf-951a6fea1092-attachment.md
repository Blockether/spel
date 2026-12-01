## GET http://localhost:39475/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Tue, 01 Dec 2026 14:02:36 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:39475/health' \
  -H 'Authorization: Bearer test-token'
```
