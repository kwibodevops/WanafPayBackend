# Frontend

```
nano ~/update-wanafpay.sh
```

```
#!/bin/bash

set -e

cd /root/Wanafpay/wanafPayFrontend

echo "Building WanafPay frontend..."

npm run build

echo "Deploying frontend..."

cp -a dist/. /var/www/wanafpay/

echo "WanafPay deployment successful!"
```
```
chmod +x ~/update-wanafpay.sh
```
```
~/update-wanafpay.sh
```

# Backend 

```
mvn clean package -DskipTests
```

```
target/wanafpay-backend-0.1.0-SNAPSHOT.jar
```

```
systemctl restart wanafpay-backend
```