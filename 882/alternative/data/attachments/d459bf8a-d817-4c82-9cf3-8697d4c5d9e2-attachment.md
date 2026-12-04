## GET http://localhost:35391/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 04 Dec 2026 11:37:36 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:35391/health' \
  -H 'Authorization: Bearer test-token'
```
