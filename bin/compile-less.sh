#!/bin/bash

# lessc >= 4.6.5 ei luo puuttuvia kohdehakemistoja rekursiivisesti
mkdir -p resources/public/css/compiled

for FILE in resources/less/*-site.less; do
  NAME=${FILE##*/}
  BASE=${NAME%.less}
  node_modules/less/bin/lessc $FILE resources/public/css/compiled/${BASE}.css;
done