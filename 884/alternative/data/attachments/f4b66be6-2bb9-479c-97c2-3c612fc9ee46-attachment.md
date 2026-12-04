## DELETE http://localhost:43491/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 04 Dec 2026 15:43:41 GMT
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
curl 'http://localhost:43491/echo' \
  -X DELETE
```
