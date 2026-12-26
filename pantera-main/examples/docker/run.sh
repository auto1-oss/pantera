#!/bin/bash

set -e
set -x

# Pull an image from docker hub.
docker pull ubuntu

# Login to pantera.
docker login --username admin --password 'Example-Pass-123!' http://localhost:8080

img="localhost:8080/my-docker/myfirstimage"
# Push the pulled image to pantera.
docker image tag ubuntu $img
docker push $img

# Pull the pushed image from pantera.
docker image rm $img
docker pull $img
