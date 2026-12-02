#!/bin/bash

OUTPUT="benchmark_raw.txt"

echo "Starting benchmark..."
echo "" > "$OUTPUT"

for i in 1 2 3 4 5
do
    echo "===== Run $i =====" | tee -a "$OUTPUT"

    /usr/bin/time -v -o "memory_run_$i.txt" \
        env MAVEN_OPTS="-Xmx16g" mvn exec:java \
        -Dexec.mainClass="org.example.Main2" \
        -Dexec.args="queries-sparql.txt -mode none" \
        2>&1 | tee -a "$OUTPUT"

    echo "Memory measurement for Run $i:" | tee -a "$OUTPUT"
    grep "Maximum resident set size" "memory_run_$i.txt" | tee -a "$OUTPUT"

    echo "" >> "$OUTPUT"
done

echo ""
echo "Benchmark finished."
echo "Raw results saved in $OUTPUT"