## GET http://localhost:36393/health → 200 OK

### Request Headers
```
X-Service: billing
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 11 Dec 2026 13:08:32 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:36393/health' \
  -H 'X-Service: billing'
```
