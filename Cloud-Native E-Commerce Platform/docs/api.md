# API Reference

Base URLs (local):
- Product service: http://localhost:8010
- Order service: http://localhost:8020
- Payment service: http://localhost:8030

## Product service
- `GET /health`
- `GET /products`
- `POST /products`
- `GET /products/{product_id}`
- `PUT /products/{product_id}`
- `DELETE /products/{product_id}`

## Order service
- `GET /health`
- `GET /orders?limit=50&before=<order_id>` (through the gateway)
- `POST /orders`
- `GET /orders/{order_id}`

The gateway derives listing scope from the bearer token: customers see their own
orders, and admins can list across customers. The response is a JSON array ordered
newest first. The default page size is 50; specify `limit` from 1 to 100. To
continue, pass the last order ID from the previous page as `before`. A short or
empty page means there are no more orders in that direction.

The internal order service requires the shared `ORDER_LIST_TOKEN` for listing.

## Payment service
- `GET /health`
- `GET /payments`
- `POST /payments`
- `GET /payments/{payment_id}`
