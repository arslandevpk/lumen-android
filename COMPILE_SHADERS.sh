#!/bin/bash

# Vulkan Shader Compiler Script
# This script compiles GLSL shaders to SPIR-V using glslangValidator

set -e

# Path definitions — resolve relative to repo root
REPO_ROOT="$(cd "$(dirname "$0")" && pwd)"
SHADER_DIR="${1:-$REPO_ROOT/src/shaders}"
OUTPUT_DIR="${REPO_ROOT}/assets/vulkan"

echo "Compiling shaders from $SHADER_DIR to $OUTPUT_DIR"

# Create output directory
mkdir -p "$OUTPUT_DIR"

# Define shader file list
SHADERS=(
    "fullscreen.vert.glsl:fullscreen.vert.spv"
    "nebula_tunnel.frag.glsl:nebula_tunnel.frag.spv"
    "liquid_ferrofluid.frag.glsl:liquid_ferrofluid.frag.spv"
    "synthwave_horizon.frag.glsl:synthwave_horizon.frag.spv"
    "particle_ocean.vert.glsl:particle_ocean.vert.spv"
    "particle_ocean.frag.glsl:particle_ocean.frag.spv"
)

# Compile each shader
for shader in "${SHADERS[@]}"; do
    IFS=':' read -r input output <<< "$shader"
    shader_path="$SHADER_DIR/$input"
    output_path="$OUTPUT_DIR/$output"

    if [ -f "$shader_path" ]; then
        echo "Compiling: $input -> $output"
        glslangValidator -V "$shader_path" -o "$output_path"
        echo "✓ $input compiled successfully"
    else
        echo "⚠ $input not found, skipping"
    fi
done

echo ""
echo "=== Compilation Summary ==="
echo "To verify the compiled SPIR-V:"
echo "  glslangValidator -V $OUTPUT_DIR/*.spv"
echo ""
echo "To disassemble a shader:"
echo "  glslangValidator -x $OUTPUT_DIR/nebula_tunnel.frag.spv"
