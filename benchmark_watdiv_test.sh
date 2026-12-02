#!/bin/bash

OUTPUT="benchmark_watdiv_raw.txt"

echo "Starting WatDiv benchmark..."
echo "" > "$OUTPUT"

for i in 1 2 3 4 5
do
    echo "===== WatDiv Run $i =====" | tee -a "$OUTPUT"

    /usr/bin/time -v -o "watdiv_memory_run_$i.txt" \
        env MAVEN_OPTS="-Xmx16g" mvn exec:java \
        -Dexec.mainClass="org.example.Main2" \
        -Dexec.args="benchmark_watdiv10M_20queries_v2.txt -mode none" \
        2>&1 | tee -a "$OUTPUT"

    echo "Memory measurement for Run $i:" | tee -a "$OUTPUT"
    grep "Maximum resident set size" "watdiv_memory_run_$i.txt" | tee -a "$OUTPUT"

    echo "" >> "$OUTPUT"
done

echo ""
echo "WatDiv benchmark finished."
echo "Raw results saved in $OUTPUT"