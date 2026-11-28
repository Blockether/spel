## DELETE http://localhost:45773/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Sat, 28 Nov 2026 19:07:34 GMT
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
curl 'http://localhost:45773/echo' \
  -X DELETE
```
