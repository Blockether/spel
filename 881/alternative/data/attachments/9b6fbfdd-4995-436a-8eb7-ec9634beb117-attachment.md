## GET http://localhost:41529/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 04 Dec 2026 09:55:06 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:41529/health' \
  -H 'Authorization: Bearer test-token'
```
