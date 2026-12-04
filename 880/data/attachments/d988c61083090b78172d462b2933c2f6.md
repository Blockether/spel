## DELETE http://localhost:34935/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 04 Dec 2026 05:48:23 GMT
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
curl 'http://localhost:34935/echo' \
  -X DELETE
```
