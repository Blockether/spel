## DELETE http://localhost:33541/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 10 Dec 2026 00:46:35 GMT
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
curl 'http://localhost:33541/echo' \
  -X DELETE
```
