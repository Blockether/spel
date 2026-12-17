## DELETE http://localhost:35993/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Thu, 17 Dec 2026 10:10:48 GMT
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
curl 'http://localhost:35993/echo' \
  -X DELETE
```
