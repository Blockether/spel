## DELETE http://localhost:38815/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 11 Dec 2026 08:00:08 GMT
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
curl 'http://localhost:38815/echo' \
  -X DELETE
```
