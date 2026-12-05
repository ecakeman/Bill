CREATE DATABASE IF NOT EXISTS billing CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS customer CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;
CREATE DATABASE IF NOT EXISTS catalog CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;

-- Local development credentials only. Every service is restricted to its own schema.
CREATE USER IF NOT EXISTS 'billing'@'%' IDENTIFIED BY 'billing_dev';
CREATE USER IF NOT EXISTS 'customer'@'%' IDENTIFIED BY 'customer_dev';
CREATE USER IF NOT EXISTS 'catalog'@'%' IDENTIFIED BY 'catalog_dev';
GRANT ALL PRIVILEGES ON billing.* TO 'billing'@'%';
GRANT ALL PRIVILEGES ON customer.* TO 'customer'@'%';
GRANT ALL PRIVILEGES ON catalog.* TO 'catalog'@'%';
