## DELETE http://localhost:45433/echo → 200 OK

### Response Headers
```
content-length: 34
content-type: application/json
date: Fri, 04 Dec 2026 11:37:35 GMT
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
curl 'http://localhost:45433/echo' \
  -X DELETE
```
