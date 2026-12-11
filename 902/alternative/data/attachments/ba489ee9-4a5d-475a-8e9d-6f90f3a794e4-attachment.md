## GET http://localhost:42145/health → 200 OK

### Request Headers
```
Authorization: Bearer test-token
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 11 Dec 2026 09:31:45 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:42145/health' \
  -H 'Authorization: Bearer test-token'
```
