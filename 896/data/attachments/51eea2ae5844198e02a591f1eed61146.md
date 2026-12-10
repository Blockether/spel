## DELETE http://localhost:40215/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 10 Dec 2026 03:04:56 GMT
```

### Response Body
```json
{
  "method": "DELETE",
  "path": "/echo"
}
```

### cURL
```bash
curl 'http://localhost:40215/echo' \
  -X DELETE
```
