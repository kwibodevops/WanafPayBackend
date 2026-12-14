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