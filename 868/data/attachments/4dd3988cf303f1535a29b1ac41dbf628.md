## DELETE http://localhost:45537/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Sun, 29 Nov 2026 14:40:27 GMT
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
curl 'http://localhost:45537/echo' \
  -X DELETE
```
