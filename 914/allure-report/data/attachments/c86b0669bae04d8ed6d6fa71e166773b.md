## DELETE http://localhost:33581/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 17 Dec 2026 08:01:02 GMT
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
curl 'http://localhost:33581/echo' \
  -X DELETE
```
