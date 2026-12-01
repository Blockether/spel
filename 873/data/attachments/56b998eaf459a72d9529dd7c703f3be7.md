## DELETE http://localhost:42413/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Tue, 01 Dec 2026 14:02:39 GMT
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
curl 'http://localhost:42413/echo' \
  -X DELETE
```
