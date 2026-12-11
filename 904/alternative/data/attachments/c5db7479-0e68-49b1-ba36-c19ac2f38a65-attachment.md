## GET http://localhost:44029/health → 200 OK

### Request Headers
```
X-Service: billing
```

### Response Headers
```
content-length: 15
content-type: application/json
date: Fri, 11 Dec 2026 10:55:20 GMT
```

### Response Body
```json
{
  "status": "ok"
}
```

### cURL
```bash
curl 'http://localhost:44029/health' \
  -H 'X-Service: billing'
```
