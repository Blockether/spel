## GET http://localhost:41381/echo?id=1 → 200 OK

### Response Headers
```
content-length: 46
content-type: application/json
date: Thu, 17 Dec 2026 07:38:30 GMT
```

### Response Body
```json
{
  "method": "GET",
  "path": "/echo",
  "query": "id=1"
}
```

### cURL
```bash
curl 'http://localhost:41381/echo?id=1'
```
