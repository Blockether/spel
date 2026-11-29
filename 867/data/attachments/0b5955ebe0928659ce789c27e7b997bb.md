## DELETE http://localhost:42401/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Sun, 29 Nov 2026 14:07:19 GMT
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
curl 'http://localhost:42401/echo' \
  -X DELETE
```
