#pragma once
#include <cstddef>
#include <cstdint>
#include <memory>
#include <stdexcept>

class VoxHtp {
public:
  explicit VoxHtp(const char *file);
  ~VoxHtp();
  VoxHtp(const VoxHtp &) = delete;
  VoxHtp &operator=(const VoxHtp &) = delete;
  void run(const float *features, float *output);
  struct Scope {
    explicit Scope(VoxHtp *ptr);
    ~Scope();
    Scope(const Scope &) = delete;
    Scope &operator=(const Scope &) = delete;

  private:
    VoxHtp *ptr;
  };
  int steps() const;

private:
  void reset();
  struct Impl;
  std::unique_ptr<Impl> core;
};
extern thread_local VoxHtp *voxEncoder;
