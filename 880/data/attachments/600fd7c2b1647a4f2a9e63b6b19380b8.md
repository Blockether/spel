## GET http://localhost:41027/health → 200 OK

### Request Headers
```
X-Service: billing
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 04 Dec 2026 05:48:29 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:41027/health' \
  -H 'X-Service: billing'
```
