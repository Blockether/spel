## GET http://localhost:38927/health → 200 OK

### Request Headers
```
X-Service: billing
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 04 Dec 2026 14:44:32 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:38927/health' \
  -H 'X-Service: billing'
```
