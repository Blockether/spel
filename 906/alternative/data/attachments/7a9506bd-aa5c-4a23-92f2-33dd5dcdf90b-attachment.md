## DELETE http://localhost:42825/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 11 Dec 2026 13:39:29 GMT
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
curl 'http://localhost:42825/echo' \
  -X DELETE
```
