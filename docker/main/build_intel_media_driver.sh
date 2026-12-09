#!/bin/bash
set -euxo pipefail

# Keep transport restrictions consistent for every download in this stage.
download_https() {
    curl --proto '=https' --proto-redir '=https' -fsSL "$@"
}


# Intel media driver is x86_64-only. Create empty rootfs on other arches so
# the downstream COPY --from has a valid source.
if [[ "$(uname -m)" != "x86_64" ]]; then
    mkdir -p /rootfs
    exit 0
fi

MEDIA_DRIVER_VERSION="intel-media-25.2.6"
MEDIA_DRIVER_SHA256="ba0f124c8e08e0675725f9631b7b1b1c371944b31b7a58a62d2c99338e7ce230"
GMMLIB_VERSION="intel-gmmlib-22.7.2"
GMMLIB_SHA256="36f2ff2b59158d1253a33d735f4e35a1b5740c4751818bdaa222b8ddf96ee881"
# SHA-256 of Intel's apt signing key (GPG primary fingerprints
# E0258B57D9C442D5DB1855C271740E4DE392BFE3 and
# 4E9EFCDEF82800256C1E7C64B02DB9BD8C321DCB); update if Intel rotates it.
INTEL_GRAPHICS_GPG_SHA256="2a75e2fc92645f63d39190100969e3b6fe2417b8c9ff0f0bc91951e6d8198888"

apt-get -qq update
apt-get -qq install -y curl wget gnupg ca-certificates cmake g++ make pkg-config

# Use Intel's jammy repo for newer libva-dev (2.22) which provides the
# VVC/VVC-decode headers required by media-driver 25.x
download_https --output /tmp/intel-graphics.key https://repositories.intel.com/gpu/intel-graphics.key
echo "${INTEL_GRAPHICS_GPG_SHA256}  /tmp/intel-graphics.key" | sha256sum -c -
gpg --yes --dearmor --output /usr/share/keyrings/intel-graphics.gpg /tmp/intel-graphics.key
rm -f /tmp/intel-graphics.key
echo "deb [arch=amd64 signed-by=/usr/share/keyrings/intel-graphics.gpg] https://repositories.intel.com/gpu/ubuntu jammy client" > /etc/apt/sources.list.d/intel-gpu-jammy.list
apt-get -qq update
apt-get -qq install -y libva-dev

# Build gmmlib (required by media-driver)
download_https --output gmmlib.tar.gz "https://github.com/intel/gmmlib/archive/refs/tags/${GMMLIB_VERSION}.tar.gz"
echo "${GMMLIB_SHA256}  gmmlib.tar.gz" | sha256sum -c -
mkdir /tmp/gmmlib
tar -xf gmmlib.tar.gz -C /tmp/gmmlib --strip-components 1
cmake -S /tmp/gmmlib -B /tmp/gmmlib/build -DCMAKE_BUILD_TYPE=Release
make -C /tmp/gmmlib/build -j"$(nproc)"
make -C /tmp/gmmlib/build install

# Build intel-media-driver
download_https --output media-driver.tar.gz "https://github.com/intel/media-driver/archive/refs/tags/${MEDIA_DRIVER_VERSION}.tar.gz"
echo "${MEDIA_DRIVER_SHA256}  media-driver.tar.gz" | sha256sum -c -
mkdir /tmp/media-driver
tar -xf media-driver.tar.gz -C /tmp/media-driver --strip-components 1
cmake -S /tmp/media-driver -B /tmp/media-driver/build \
    -DCMAKE_BUILD_TYPE=Release \
    -DENABLE_KERNELS=ON \
    -DENABLE_NONFREE_KERNELS=ON \
    -DCMAKE_INSTALL_PREFIX=/usr \
    -DCMAKE_INSTALL_LIBDIR=/usr/lib/x86_64-linux-gnu \
    -DCMAKE_C_FLAGS="-Wno-error" \
    -DCMAKE_CXX_FLAGS="-Wno-error"
make -C /tmp/media-driver/build -j"$(nproc)"

# Install driver to rootfs for COPY --from
make -C /tmp/media-driver/build install DESTDIR=/rootfs
strip --strip-unneeded /rootfs/usr/lib/x86_64-linux-gnu/dri/iHD_drv_video.so
