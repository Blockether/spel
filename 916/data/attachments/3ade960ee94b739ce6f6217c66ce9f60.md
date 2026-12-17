## DELETE http://localhost:42745/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 17 Dec 2026 15:49:01 GMT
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
curl 'http://localhost:42745/echo' \
  -X DELETE
```
