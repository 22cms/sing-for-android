// Host parity harness for app/src/main/cpp/bandscnet_dsp.cpp.
//
// Reads the fixtures produced by tools/bandscnet_ref.py, runs the native DSP on
// them and writes the same outputs so a Python checker can diff them. This is
// how the Android DSP path is verified without a device.
//
// Build (from the repo root):
//   gcc -O2 -I extern/kissfft -c extern/kissfft/kiss_fft.c -o /tmp/kiss_fft.o
//   gcc -O2 -I extern/kissfft -c extern/kissfft/kiss_fftr.c -o /tmp/kiss_fftr.o
//   g++ -O2 -std=c++17 -I app/src/main/cpp -I extern/kissfft \
//       app/src/main/cpp/bandscnet_dsp.cpp tools/bandscnet_dsp_host.cpp \
//       /tmp/kiss_fft.o /tmp/kiss_fftr.o -o /tmp/bandscnet_dsp_host
#include <cstdio>
#include <cstdlib>
#include <string>
#include <vector>

#include "bandscnet_dsp.h"

static std::vector<float> read_floats(const std::string& path, size_t expected) {
    std::vector<float> data(expected, 0.0f);
    FILE* fh = std::fopen(path.c_str(), "rb");
    if (!fh) {
        std::fprintf(stderr, "cannot open %s\n", path.c_str());
        std::exit(1);
    }
    size_t got = std::fread(data.data(), sizeof(float), expected, fh);
    std::fclose(fh);
    if (got != expected) {
        std::fprintf(stderr, "%s: got %zu floats, expected %zu\n", path.c_str(), got, expected);
        std::exit(1);
    }
    return data;
}

static void write_floats(const std::string& path, const std::vector<float>& data) {
    FILE* fh = std::fopen(path.c_str(), "wb");
    if (!fh) {
        std::fprintf(stderr, "cannot write %s\n", path.c_str());
        std::exit(1);
    }
    std::fwrite(data.data(), sizeof(float), data.size(), fh);
    std::fclose(fh);
}

int main(int argc, char** argv) {
    if (argc < 2) {
        std::fprintf(stderr, "usage: %s <fixture-dir>\n", argv[0]);
        return 1;
    }
    const std::string dir = argv[1];
    using Dsp = sing::BandscnetDsp;
    const size_t blockFloats = Dsp::BLOCK * 2;

    std::vector<float> pcm = read_floats(dir + "/in.f32", blockFloats * 3);
    std::vector<float> fake1 = read_floats(dir + "/fake_out.bin", Dsp::OUTPUT_SIZE);
    std::vector<float> fake2 = read_floats(dir + "/fake_out2.bin", Dsp::OUTPUT_SIZE);

    Dsp dsp;
    std::vector<float> tensor(Dsp::INPUT_SIZE);
    std::vector<float> vocal(blockFloats);
    std::vector<float> accomp(blockFloats);

    // Block 1 analysis, then synthesis with the provided fake prediction.
    dsp.analyze(pcm.data(), tensor.data());
    write_floats(dir + "/out_analysis1.bin", tensor);
    dsp.synthesize(fake1.data(), vocal.data(), accomp.data());
    write_floats(dir + "/out_block1.bin", vocal);   // vocals only
    write_floats(dir + "/out_accomp1.bin", accomp);

    // Block 2: history and previous-frame cache carry over.
    dsp.analyze(pcm.data() + blockFloats, tensor.data());
    write_floats(dir + "/out_analysis2.bin", tensor);
    dsp.synthesize(fake2.data(), vocal.data(), accomp.data());
    write_floats(dir + "/out_block2.bin", vocal);
    write_floats(dir + "/out_accomp2.bin", accomp);
    std::printf("native DSP fixtures written to %s\n", dir.c_str());
    return 0;
}
