## DELETE http://localhost:42227/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Tue, 08 Dec 2026 12:09:03 GMT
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
curl 'http://localhost:42227/echo' \
  -X DELETE
```
