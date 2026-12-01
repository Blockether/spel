## DELETE http://localhost:33521/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Tue, 01 Dec 2026 16:43:53 GMT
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
curl 'http://localhost:33521/echo' \
  -X DELETE
```
