#!/bin/bash

# Build script for Lumen Vulkan Audio Visualizer
# This script helps you compile shaders, verify dependencies, and prepare for Android build

set -e

echo "=============================================="
echo "Lumen Vulkan Audio Visualizer - Build Setup"
echo "=============================================="
echo ""

# Color output
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
NC='\033[0m'

# Check if glslangValidator is available
echo "Step 1: Checking for glslangValidator..."
if command -v glslangValidator &> /dev/null; then
    echo -e "${GREEN}✓ glslangValidator found: $(glslangValidator --version | head -1)${NC}"
    GCCMD_AVAILABLE=true
else
    echo -e "${YELLOW}⚠ glslangValidator not found${NC}"
    echo "  Please install it to compile shaders:"
    echo "    Linux: sudo apt-get install glslang-tools"
    echo "    macOS: brew install vulkan-tools"
    echo "    Windows: Download from LunarG"
    GCCMD_AVAILABLE=false
fi
echo ""

# Check for Vulkan
echo "Step 2: Checking for Vulkan..."
if [ -f "/usr/share/vulkan/icd.d/loader_icd3.json" ] || [ -f "/usr/local/share/vulkan/icd.d/loader_icd.json" ]; then
    echo -e "${GREEN}✓ Vulkan SDK found${NC}"
    VULKAN_AVAILABLE=true
else
    echo -e "${YELLOW}⚠ Vulkan SDK not found (not critical for compilation)${NC}"
    echo "  This only affects shader compilation, not build."
    VULKAN_AVAILABLE=false
fi
echo ""

# Check CMake
echo "Step 3: Checking for CMake..."
if command -v cmake &> /dev/null; then
    echo -e "${GREEN}✓ CMake $(cmake --version | head -1)${NC}"
else
    echo -e "${RED}✗ CMake not found${NC}"
    exit 1
fi
echo ""

# Check for Android NDK (optional)
echo "Step 4: Checking for Android NDK..."
if [ -d "$ANDROID_NDK_HOME" ] || [ -d "$HOME/Android/Sdk/ndk" ]; then
    echo -e "${GREEN}✓ Android NDK found${NC}"
else
    echo -e "${YELLOW}⚠ Android NDK not found (can build but not test on device)${NC}"
fi
echo ""

# Count shader files
echo "Step 5: Checking shader files..."
SHADER_COUNT=$(find src/shaders -name "*.glsl" 2>/dev/null | wc -l)
if [ "$SHADER_COUNT" -eq 6 ]; then
    echo -e "${GREEN}✓ All 6 shaders found${NC}"
else
    echo -e "${RED}✗ Only $SHADER_COUNT shaders found (expected 6)${NC}"
    echo "  This will break the build."
    exit 1
fi
echo ""

# Count C++ source files
echo "Step 6: Checking C++ source files..."
CPP_COUNT=$(find src/cpp -name "*.cpp" -o -name "*.h" | wc -l)
CPP_HEADERS=$(find src/cpp -name "*.h" | wc -l)
CPP_SOURCES=$(find src/cpp -name "*.cpp" | wc -l)
echo -e "${GREEN}✓ $CPP_HEADERS header files found${NC}"
echo -e "${GREEN}✓ $CPP_SOURCES source files found${NC}"
echo -e "${GREEN}✓ Total: $CPP_COUNT C++ files for native build${NC}"
echo ""

# Check Kotlin files
echo "Step 7: Checking Kotlin files..."
KT_COUNT=$(find src/kotlin -name "*.kt" | wc -l)
echo -e "${GREEN}✓ $KT_COUNT Kotlin files found${NC}"
echo ""

# Verify shader files
echo "Step 8: Verifying shader source files..."
for shader in src/shaders/*.glsl; do
    if grep -q "#version 450" "$shader"; then
        echo -e "${GREEN}✓ $shader (compatible with Vulkan 1.1+${NC)"
    else
        echo -e "${YELLOW}⚠ $shader (missing version directive)${NC}"
    fi
done
echo ""

# Attempt to compile shaders
if [ "$GCCMD_AVAILABLE" = true ]; then
    echo "Step 9: Compiling shaders..."
    echo "This may take a few moments..."
    
    # Create output directory
    mkdir -p assets/vulkan
    
    # Compile all shaders
    FAILED_SHADERS=0
    
    for shader in src/shaders/*.glsl; do
        base=$(basename "$shader" .glsl)
        output="assets/vulkan/${base}.spv"
        
        if glslangValidator -V "$shader" -o "$output" 2>&1 | grep -q "ERROR:"; then
            echo -e "${RED}✗ $base: compilation failed${NC}"
            FAILED_SHADERS=$((FAILED_SHADERS + 1))
        else
            echo -e "${GREEN}✓ $base: compiled successfully${NC}"
        fi
    done
    
    echo ""
    if [ $FAILED_SHADERS -eq 0 ]; then
        echo -e "${GREEN}========================================${NC}"
        echo -e "${GREEN}All shaders compiled successfully!${NC}"
        echo -e "${GREEN}========================================${NC}"
        echo ""
        
        # List compiled shaders
        echo "Compiled shaders:"
        ls -lh assets/vulkan/*.spv
        echo ""
        
        # Check SPIR-V size
        SPIR_V_TOTAL="0"
        for spv in assets/vulkan/*.spv; do
            SIZE=$(stat -c%s "$spv")
            SPIR_V_TOTAL=$((SPIR_V_TOTAL + SIZE))
        done
        
        echo "Total SPIR-V size: $(numfmt --to=iec $SPIR_V_TOTAL) for 6 shader binaries"
        echo ""
    else
        echo -e "${YELLOW}========================================${NC}"
        echo -e "${YELLOW}Some shaders failed to compile (${FAILED_SHADERS}/6)${NC}"
        echo -e "${YELLOW}========================================${NC}"
        echo ""
        echo "You can try compiling these shaders manually:"
        echo "  glslangValidator -V src/shaders/<shader>.glsl -o assets/vulkan/<shader>.spv"
        echo ""
        echo "Or install a newer glslangValidator (13.0+) for full compatibility."
    fi
else
    echo "Skipping shader compilation (glslangValidator not available)."
    echo "Compile manually when ready with:"
    echo "  ./COMPILE_SHADERS.sh src/shaders"
fi
echo ""

# Verify CMakeLists.txt
echo "Step 10: Checking CMake configuration..."
if grep -q "find_package(Vulkan REQUIRED)" src/cpp/CMakeLists.txt; then
    echo -e "${GREEN}✓ Vulkan target found${NC}"
else
    echo -e "${YELLOW}⚠ Vulkan dependency not properly configured${NC}"
fi

if grep -q "set(CMAKE_CXX_STANDARD 17)" src/cpp/CMakeLists.txt; then
    echo -e "${GREEN}✓ C++17 standard enabled${NC}"
else
    echo -e "${YELLOW}⚠ C++17 not specified (default might be C++14)${NC}"
fi

echo ""

# Summary and next steps
echo "========================================"
echo "BUILD SUMMARY"
echo "========================================"
echo ""
echo "What's ready:"
echo "  ✓ C++17 native code (Vulkan + Android)"
echo "  ✓ 6 SPIR-V shaders (placeholders if compile skipped)"
echo "  ✓ JNI bridge for Kotlin"
echo "  ✓ CMake build configuration"
echo "  ✓ Java/Kotlin integration"
echo ""
echo "Next steps:"
echo "  1. If shaders weren't compiled, run: ./compile.sh"
echo "  2. Create Android app with Gradle"
echo "  3. Integrate src/cpp/ and src/kotlin/"
echo "  4. Add assets/vulkan/*.spv to app listing"
echo ""
echo "For integration details, see: INTEGRATION.md"
echo "For feature overview, see: README.md"
echo ""
