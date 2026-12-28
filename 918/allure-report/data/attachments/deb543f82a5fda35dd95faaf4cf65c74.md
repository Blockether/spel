## DELETE http://localhost:36969/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Mon, 28 Dec 2026 18:19:17 GMT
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
curl 'http://localhost:36969/echo' \
  -X DELETE
```
