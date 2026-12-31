### Traffic Violation Evidence Assistant ###

## Docker 

#### DB구성
docker run -d  -p 5432:5432 --network tvea-network \
--name tvea-postgres \
-e POSTGRES_USER=postgres \
-e POSTGRES_PASSWORD=1234 \
postgres:16


#### 스프링 이미지 빌드
docker build -t traffic-evidence-analyzer:test .



#### 옵션으로 컨테이너 실행하기
docker run -d -p 8080:8080 --network tvea-network \
-e DB_URL="jdbc:postgresql://tvea-postgres:5432/tvea" \
-e DB_USERNAME=tvea \
-e DB_PASSWORD=1234 \
-e AWS_S3_BUCKET="amz-s3-tvea-bucket" \
-e AWS_ACCESS_KEY_ID="aws key" \
-e AWS_SECRET_ACCESS_KEY="aws key" \
-e INTERNAL_TOKEN="put your tokenn" \
-e SPRING_INTERNAL_TOKEN="put your tocken" \
--name testBackend traffic-evidence-analyzer:test



#### .env파일로 실행하기
docker run -d -p 8080:8080 --network tvea-network \
--env-file .env \
--name testBackend traffic-evidence-analyzer:test
