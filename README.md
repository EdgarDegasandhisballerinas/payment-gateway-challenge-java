# Instructions for candidates

This is the Java version of the Payment Gateway challenge. If you haven't already read this [README.md](https://github.com/cko-recruitment/) on the details of this exercise, please do so now.

## Requirements
- JDK 17
- Docker

## Template structure

src/ - A skeleton SpringBoot Application

test/ - Some simple JUnit tests

imposters/ - contains the bank simulator configuration. Don't change this

.editorconfig - don't change this. It ensures a consistent set of rules for submissions when reformatting code

docker-compose.yml - configures the bank simulator


## API Documentation
For documentation openAPI is included, and it can be found under the following url: **http://localhost:8090/swagger-ui/index.html**

**Feel free to change the structure of the solution, use a different library etc.**

## Solution notes
See [DESIGN.md](DESIGN.md) for the implementation overview, design decisions, assumptions, test coverage and local run instructions.

## Running locally

Build the executable jar and start the app (port 8090):

```bash
./gradlew bootJar
java -jar build/libs/payment-gateway-challenge-java-0.0.1-SNAPSHOT.jar
```

To exercise the full payment flow, start the bank simulator first:

```bash
docker-compose up -d bank_simulator
```

Or build and run the whole stack, including the app, in containers:

```bash
docker-compose up --build
```

Then open <http://localhost:8090/swagger-ui/index.html>. The bank URL is configurable via the
`BANK_API_URL` environment variable (default `http://localhost:8080/payments`).