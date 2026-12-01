## GET http://localhost:37429/health → 200 OK

### Request Headers
```
X-Service: billing
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Tue, 01 Dec 2026 16:43:54 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:37429/health' \
  -H 'X-Service: billing'
```
